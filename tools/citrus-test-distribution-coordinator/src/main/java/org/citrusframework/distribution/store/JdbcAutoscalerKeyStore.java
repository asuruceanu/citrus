/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.citrusframework.distribution.store;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

import org.citrusframework.distribution.auth.InvalidAccountField;

import static org.citrusframework.distribution.store.JdbcAccountStore.audit;
import static org.citrusframework.distribution.store.JdbcAccountStore.update;
import static org.citrusframework.distribution.store.JdbcBrowserSessionStore.value;

/** Keys that let an autoscaler read the worker demand of chosen pools. Only a hash of each key is stored. */
public final class JdbcAutoscalerKeyStore {
    public record Metadata(String id, String name, String keyPrefix, String issuer, Instant issuedAt,
                           Instant revokedAt, String status, Set<String> poolIds) { }
    public record Identity(String id, Set<String> poolIds) { }

    private final JdbcDistributionStore database;
    private final LongSupplier clock;

    public JdbcAutoscalerKeyStore(JdbcDistributionStore database, LongSupplier clock) {
        this.database = database;
        this.clock = clock;
    }

    public String issue(String actor, String name, Set<String> poolIds, String keyPrefix, String sha256Hex) {
        if (name == null || name.isBlank() || name.length() > 255) {
            throw new InvalidAccountField("name", "Enter a name of at most 255 characters.");
        }
        if (poolIds.isEmpty()) {
            throw new InvalidAccountField("poolIds", "Select at least one independent pool.");
        }
        String id = UUID.randomUUID().toString();
        return database.transact("issue autoscaler key", conn -> {
            JdbcAccountStore.lockAndCheckAdmin(conn, actor);
            long now = clock.getAsLong();
            update(conn, "INSERT INTO dist_autoscaler_keys (key_id,name,key_prefix,key_hash,issued_by,issued_at) VALUES (?,?,?,?,?,?)",
                    id, name.strip(), keyPrefix, sha256Hex, actor, now);
            // Locked in ascending ID order, like every change of several pools, so that two cannot deadlock.
            for (String pool : poolIds.stream().sorted(Comparator.nullsFirst(Comparator.naturalOrder())).toList()) {
                // The row lock keeps the pool from being deleted or changed until the key is committed.
                if (value(conn, "SELECT pool_id FROM dist_agent_pools WHERE pool_id=? FOR UPDATE", pool) == null) {
                    throw new NoSuchElementException();
                }
                if (value(conn, "SELECT provisioning_revision FROM dist_agent_pools WHERE pool_id=?", pool) != null) {
                    throw new InvalidAccountField("poolIds", "Autoscaler keys work with independent pools only.");
                }
                update(conn, "INSERT INTO dist_autoscaler_key_pools (key_id,pool_id) VALUES (?,?)", id, pool);
            }
            audit(conn, now, actor, "AUTOSCALER_KEY_ISSUED", id);
            return id;
        });
    }

    public List<Metadata> list(String actor) {
        return database.transact("list autoscaler keys", conn -> {
            JdbcAccountStore.lockAndCheckAdmin(conn, actor);
            try (var stmt = conn.prepareStatement("""
                    SELECT key_id,name,key_prefix,issued_by,issued_at,revoked_at FROM dist_autoscaler_keys
                    ORDER BY issued_at,key_id
                    """); var rows = stmt.executeQuery()) {
                var list = new ArrayList<Metadata>();
                while (rows.next()) {
                    String id = rows.getString(1);
                    long time = rows.getLong(6);
                    Instant revoked = rows.wasNull() ? null : Instant.ofEpochMilli(time);
                    list.add(new Metadata(id, rows.getString(2), rows.getString(3), rows.getString(4),
                            Instant.ofEpochMilli(rows.getLong(5)), revoked, revoked == null ? "Active" : "Revoked",
                            pools(conn, id)));
                }
                return list;
            }
        });
    }

    public void revoke(String actor, String id) {
        database.transact("revoke autoscaler key", conn -> {
            JdbcAccountStore.lockAndCheckAdmin(conn, actor);
            long now = clock.getAsLong();
            if (value(conn, "SELECT key_id FROM dist_autoscaler_keys WHERE key_id=?", id) == null) {
                throw new NoSuchElementException();
            }
            if (update(conn, "UPDATE dist_autoscaler_keys SET revoked_at=? WHERE key_id=? AND revoked_at IS NULL", now, id) == 1) {
                audit(conn, now, actor, "AUTOSCALER_KEY_REVOKED", id);
            }
            return null;
        });
    }

    /** The key with this hash, unless it was revoked. It does not depend on the account that issued it. */
    public Identity resolve(String sha256Hex) {
        return database.transact("resolve autoscaler key", conn -> {
            String id = value(conn, "SELECT key_id FROM dist_autoscaler_keys WHERE key_hash=? AND revoked_at IS NULL", sha256Hex);
            if (id == null) {
                throw new JdbcBrowserSessionStore.Unauthorized();
            }
            return new Identity(id, pools(conn, id));
        });
    }

    private static Set<String> pools(Connection conn, String id) throws SQLException {
        try (var stmt = conn.prepareStatement("SELECT pool_id FROM dist_autoscaler_key_pools WHERE key_id=? ORDER BY pool_id")) {
            stmt.setString(1, id);
            try (var rows = stmt.executeQuery()) {
                Set<String> result = new LinkedHashSet<>();
                while (rows.next()) {
                    result.add(rows.getString(1));
                }
                return result;
            }
        }
    }
}
