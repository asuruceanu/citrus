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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

import org.citrusframework.distribution.model.AgentPoolRecord;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import static org.citrusframework.distribution.store.JdbcAccountStore.audit;
import static org.citrusframework.distribution.store.JdbcAccountStore.update;
import static org.citrusframework.distribution.store.JdbcBrowserSessionStore.value;

public final class JdbcProvisionerStore {
    public record Metadata(String clientId,String name,String issuer,Instant issuedAt,Instant revokedAt,String status,
                           Set<String> poolIds,Set<String> poolNames) { }
    private final JdbcDistributionStore database;
    private final JdbcCredentialStore credentials;
    private final LongSupplier clock;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    public JdbcProvisionerStore(JdbcDistributionStore database, JdbcCredentialStore credentials, LongSupplier clock) {
        this.database = database;
        this.credentials = credentials;
        this.clock = clock;
    }

    public JdbcAccountStore.Registration issue(String actor, String label, Set<String> poolIds, Set<String> poolNames) {
        if (label == null || label.isBlank() || label.length()>255 || poolIds.isEmpty() && poolNames.isEmpty()) {
            throw new IllegalArgumentException("Supply a label and pool grants");
        }
        var issued = new JdbcAccountStore.Registration(actor,UUID.randomUUID().toString(),UUID.randomUUID().toString());
        String encoded = encoder.encode(issued.clientSecret());
        return database.transact("issue provisioner credential", conn -> {
            JdbcAccountStore.lockAndCheckAdmin(conn,actor);
            long now = clock.getAsLong();
            update(conn,"""
                    INSERT INTO dist_api_credentials (client_id,account_id,name,secret_hash,active,scope_mode,credential_kind,issued_at)
                    VALUES (?,?,?,?,TRUE,'RESTRICTED','PROVISIONER',?)
                    """,issued.clientId(),actor,label.strip(),encoded,now);
            for (String permission : List.of("pools.manage","pools.keys")) {
                update(conn,"INSERT INTO dist_credential_grants VALUES (?,?)",issued.clientId(),permission);
            }
            for (String pool : poolIds) {
                if (value(conn,"SELECT pool_id FROM dist_agent_pools WHERE pool_id=?",pool)==null) throw new NoSuchElementException();
                update(conn,"INSERT INTO dist_provisioner_pools VALUES (?,?)",issued.clientId(),pool);
            }
            for (String name : poolNames) {
                if (name.isBlank() || !name.equals(name.strip()) || name.length()>255) throw new IllegalArgumentException("Invalid pool name");
                if (value(conn,"SELECT pool_id FROM dist_agent_pools WHERE display_name=?",name)!=null
                        || value(conn,"SELECT client_id FROM dist_provisioner_reservations WHERE pool_name=?",name)!=null) {
                    throw new JdbcAccountStore.Conflict("Pool name already exists or is reserved. Select an existing pool by ID.");
                }
                update(conn,"INSERT INTO dist_provisioner_reservations (pool_name,client_id) VALUES (?,?)",name,issued.clientId());
                update(conn,"INSERT INTO dist_provisioner_issued_names VALUES (?,?)",issued.clientId(),name);
            }
            audit(conn,now,actor,"PROVISIONER_ISSUED",issued.clientId());
            return issued;
        });
    }

    public List<Metadata> list(String actor) {
        return database.transact("list provisioner credentials", conn -> {
            JdbcAccountStore.lockAndCheckAdmin(conn,actor);
            try (var stmt = conn.prepareStatement("""
                    SELECT client_id,name,account_id,issued_at,revoked_at FROM dist_api_credentials
                    WHERE credential_kind='PROVISIONER' ORDER BY issued_at,client_id
                    """); var rows = stmt.executeQuery()) {
                var list = new ArrayList<Metadata>();
                while (rows.next()) {
                    String id = rows.getString(1);
                    long time = rows.getLong(5);
                    Instant revoked = rows.wasNull() ? null : Instant.ofEpochMilli(time);
                    list.add(new Metadata(id,rows.getString(2),rows.getString(3),Instant.ofEpochMilli(rows.getLong(4)),revoked,
                            revoked==null ? "Active" : "Revoked",pools(conn,id),
                            strings(conn,"SELECT pool_name FROM dist_provisioner_reservations WHERE client_id=? AND bound_pool_id IS NULL",id)));
                }
                return list;
            }
        });
    }

    public void revoke(String actor,String id) {
        database.changeAccess("revoke provisioner credential",conn -> {
            JdbcAccountStore.lockAndCheckAdmin(conn,actor);
            long now = clock.getAsLong();
            if (value(conn,"SELECT client_id FROM dist_api_credentials WHERE credential_kind='PROVISIONER' AND client_id=?",id)==null) {
                throw new NoSuchElementException();
            }
            if (update(conn,"UPDATE dist_api_credentials SET active=FALSE,revoked_at=? WHERE client_id=? AND active",now,id)==1) {
                update(conn,"DELETE FROM dist_access_tokens WHERE client_id=?",id);
                update(conn,"DELETE FROM dist_provisioner_reservations WHERE client_id=?",id);
                audit(conn,now,actor,"PROVISIONER_REVOKED",id);
            }
            return null;
        });
    }

    public Set<String> pools(String id) {
        return database.transact("read pool grants",conn -> pools(conn,id));
    }

    private static Set<String> pools(Connection conn,String id) throws SQLException {
        return strings(conn,"SELECT pool_id FROM dist_provisioner_pools WHERE client_id=?",id);
    }

    private static Set<String> strings(Connection conn,String query,String id) throws SQLException {
        try (var stmt=conn.prepareStatement(query)) {
            stmt.setString(1,id);
            try (var rows=stmt.executeQuery()) {
                Set<String> result=new LinkedHashSet<>();
                while(rows.next()) result.add(rows.getString(1));
                return result;
            }
        }
    }

    public String bind(String bearer, AgentPoolRecord proposed) {
        return database.transact("consume pool reservation",conn -> {
            JdbcAccountStore.flag(conn,"SELECT completed FROM dist_auth_setup WHERE singleton_id=1 FOR UPDATE");
            var caller=credentials.resolve(conn,bearer);
            if (!caller.kind().equals("PROVISIONER") || !caller.permissions().contains("pools.manage")) throw new JdbcBrowserSessionStore.Forbidden();
            String id=caller.clientId();
            String name=proposed.displayName();
            if (!id.equals(value(conn,"SELECT client_id FROM dist_provisioner_reservations WHERE pool_name=?",name))) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            String existing=value(conn,"SELECT bound_pool_id FROM dist_provisioner_reservations WHERE pool_name=?",name);
            if (existing!=null) return existing;
            if (value(conn,"SELECT pool_id FROM dist_agent_pools WHERE display_name=?",name)!=null) {
                throw new JdbcAccountStore.Conflict("Pool name already exists");
            }
            JdbcDistributionStore.insertPool(conn,proposed);
            update(conn,"INSERT INTO dist_provisioner_pools VALUES (?,?)",id,proposed.poolId());
            update(conn,"UPDATE dist_provisioner_reservations SET bound_pool_id=? WHERE pool_name=?",proposed.poolId(),name);
            return proposed.poolId();
        });
    }
}
