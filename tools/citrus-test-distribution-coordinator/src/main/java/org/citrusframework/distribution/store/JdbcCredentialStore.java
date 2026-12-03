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
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

import org.citrusframework.distribution.auth.InvalidAccountField;
import org.citrusframework.distribution.auth.PermissionPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import static org.citrusframework.distribution.store.JdbcAccountStore.audit;
import static org.citrusframework.distribution.store.JdbcAccountStore.update;

public final class JdbcCredentialStore {
    public record Metadata(String id, String clientId, String name, boolean active, String scopeMode,
                           Set<String> permissions, Instant expiresAt) { }
    public record Identity(String accountId, String clientId, String kind, Set<String> permissions, long expiresAt) { }

    private final JdbcDistributionStore database;
    private final LongSupplier clock;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    public JdbcCredentialStore(JdbcDistributionStore database, LongSupplier clock) {
        this.database = database;
        this.clock = clock;
    }

    public List<Metadata> list(String owner) {
        return database.transact("list personal credentials", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT client_id, name, active, scope_mode, expires_at FROM dist_api_credentials
                    WHERE account_id = ? AND credential_kind = 'ACCOUNT' ORDER BY issued_at, client_id
                    """)) {
                stmt.setString(1, owner);
                try (var rows = stmt.executeQuery()) {
                    var result = new ArrayList<Metadata>();
                    while (rows.next()) {
                        String id = rows.getString(1);
                        long deadline = rows.getLong(5);
                        Instant expiry = rows.wasNull() ? null : Instant.ofEpochMilli(deadline);
                        result.add(new Metadata(id, id, rows.getString(2), rows.getBoolean(3), rows.getString(4),
                                grants(conn, id), expiry));
                    }
                    return result;
                }
            }
        });
    }

    public JdbcAccountStore.Registration create(String owner, String name, String mode, Set<String> requested, Instant expiresAt) {
        if (name == null || name.isBlank() || name.trim().length() > 255) {
            throw new InvalidAccountField("name", "Enter a credential name of up to 255 characters.");
        }
        String scope = mode == null ? "RESTRICTED" : mode;
        Set<String> permissions = requested == null ? Set.of() : Set.copyOf(requested);
        if (!("INHERIT_USER".equals(scope) && permissions.isEmpty() || "RESTRICTED".equals(scope) && !permissions.isEmpty())) {
            throw new IllegalArgumentException("Invalid scope");
        }
        var issued = new JdbcAccountStore.Registration(owner, UUID.randomUUID().toString(), UUID.randomUUID().toString());
        String hash = encoder.encode(issued.clientSecret());
        return database.transact("create personal credential", conn -> {
            JdbcAccountStore.requireActiveAccount(conn, owner);
            if (!PermissionPolicy.grants(role(conn, owner)).containsAll(permissions)) {
                throw new IllegalArgumentException("Permissions exceed owner grants");
            }
            long issuedAt = clock.getAsLong();
            if (expiresAt != null && (!expiresAt.isAfter(Instant.ofEpochMilli(issuedAt))
                    || expiresAt.isAfter(Instant.ofEpochMilli(Long.MAX_VALUE)))) {
                throw new InvalidAccountField("expiresAt", "Choose an expiry in the future within the supported date range.");
            }
            Long expiry = expiresAt == null ? null : expiresAt.toEpochMilli();
            if (expiry != null && expiry <= issuedAt) {
                throw new InvalidAccountField("expiresAt", "Choose an expiry in the future.");
            }
            update(conn, """
                    INSERT INTO dist_api_credentials (client_id,account_id,name,secret_hash,active,scope_mode,credential_kind,issued_at,expires_at)
                    VALUES (?,?,?,?,TRUE,?,'ACCOUNT',?,?)
                    """, issued.clientId(), owner, name.trim(), hash, scope, issuedAt, expiry);
            for (String permission : permissions) {
                update(conn, "INSERT INTO dist_credential_grants VALUES (?,?)", issued.clientId(), permission);
            }
            audit(conn, clock.getAsLong(), owner, "CREDENTIAL_CREATED", issued.clientId());
            return issued;
        });
    }

    public JdbcAccountStore.Registration rotate(String owner, String id) {
        var issued = new JdbcAccountStore.Registration(owner, id, UUID.randomUUID().toString());
        String hash = encoder.encode(issued.clientSecret());
        return database.transact("rotate credential", conn -> {
            if (update(conn, """
                    UPDATE dist_api_credentials SET secret_hash = ?
                    WHERE client_id = ? AND account_id = ? AND credential_kind = 'ACCOUNT' AND active
                    """, hash, id, owner) != 1) {
                throw new NoSuchElementException();
            }
            audit(conn, clock.getAsLong(), owner, "CREDENTIAL_ROTATED", id);
            return issued;
        });
    }

    public void revoke(String owner, String id) {
        if (!database.accounts().revokeCredential(owner, id)) {
            throw new NoSuchElementException();
        }
    }

    public long exchange(String id, String secret, String tokenHash, long lifetime) {
        return database.transact("exchange client credentials", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT c.secret_hash,c.expires_at FROM dist_api_credentials c
                    JOIN dist_accounts a ON a.account_id=c.account_id
                    WHERE c.client_id=? AND c.active AND a.active AND NOT a.deleted FOR UPDATE
                    """)) {
                stmt.setString(1, id);
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next() || !encoder.matches(secret, rows.getString(1))) {
                        throw new JdbcBrowserSessionStore.Unauthorized();
                    }
                    long parent = rows.getLong(2);
                    long now = clock.getAsLong();
                    if (!rows.wasNull() && parent <= now) {
                        throw new JdbcBrowserSessionStore.Unauthorized();
                    }
                    long effective = rows.wasNull() ? lifetime : Math.min(parent - now, lifetime);
                    update(conn, "INSERT INTO dist_access_tokens VALUES (?,?,?)", tokenHash, id, now + effective);
                    return effective;
                }
            }
        });
    }

    public Identity resolve(String tokenHash) {
        return database.transact("resolve bearer", conn -> resolve(conn, tokenHash));
    }

    Identity resolve(Connection conn, String tokenHash) throws SQLException {
        try (var stmt = conn.prepareStatement("""
                SELECT c.client_id,c.account_id,c.credential_kind,c.scope_mode,c.expires_at,t.expires_at,r.role_name
                FROM dist_access_tokens t JOIN dist_api_credentials c ON c.client_id=t.client_id
                JOIN dist_accounts a ON a.account_id=c.account_id JOIN dist_account_roles r ON r.account_id=a.account_id
                WHERE t.token_hash=? AND c.active AND a.active AND NOT a.deleted
                AND t.expires_at>? AND (c.expires_at IS NULL OR c.expires_at>?)
                """)) {
            long now = clock.getAsLong();
            stmt.setString(1, tokenHash);
            stmt.setLong(2, now);
            stmt.setLong(3, now);
            try (var rows = stmt.executeQuery()) {
                if (!rows.next()) {
                    throw new JdbcBrowserSessionStore.Unauthorized();
                }
                var permissions = new HashSet<>(PermissionPolicy.grants(rows.getString(7)));
                if ("RESTRICTED".equals(rows.getString(4))) {
                    permissions.retainAll(grants(conn, rows.getString(1)));
                }
                long parent = rows.getLong(5);
                long deadline = rows.wasNull() ? rows.getLong(6) : Math.min(parent, rows.getLong(6));
                return new Identity(rows.getString(2), rows.getString(1), rows.getString(3), Set.copyOf(permissions), deadline);
            }
        }
    }

    private static String role(Connection conn, String owner) throws SQLException {
        try (var stmt = conn.prepareStatement("SELECT role_name FROM dist_account_roles WHERE account_id=?")) {
            stmt.setString(1, owner);
            try (var rows = stmt.executeQuery()) {
                if (!rows.next()) {
                    throw new JdbcBrowserSessionStore.Unauthorized();
                }
                return rows.getString(1);
            }
        }
    }

    private static Set<String> grants(Connection conn, String id) throws SQLException {
        try (var stmt = conn.prepareStatement("SELECT permission_name FROM dist_credential_grants WHERE client_id=?")) {
            stmt.setString(1, id);
            try (var rows = stmt.executeQuery()) {
                Set<String> permissions = new HashSet<>();
                while (rows.next()) {
                    permissions.add(rows.getString(1));
                }
                return Set.copyOf(permissions);
            }
        }
    }
}
