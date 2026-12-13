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
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.citrusframework.distribution.auth.LocalPasswordPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** Account persistence on the distribution store's migrated, pooled database. */
public final class JdbcAccountStore {
    public static final class EmailAlreadyUsed extends IllegalStateException {
        EmailAlreadyUsed(SQLException cause) {
            super("Email already in use", cause);
        }
    }

    public enum Role { ADMIN, MAINTAINER, MEMBER }

    /** Only the successful registration caller receives the plaintext credential. */
    public record Registration(String accountId, String clientId, String clientSecret) {
        @Override
        public String toString() {
            return "Registration[accountId=" + accountId + ", clientId=" + clientId + "]";
        }
    }

    // Match the simulator authentication provider's password-check cost for unknown or inactive users.
    private static final class MissingUser {
        private static final String HASH = new BCryptPasswordEncoder().encode("missing account");
    }

    private static final String ACTIVE_ADMINS = """
            SELECT COUNT(*) FROM dist_accounts a JOIN dist_account_roles r ON a.account_id = r.account_id
            WHERE a.active AND NOT a.deleted AND r.role_name = 'ADMIN'
            """;

    private final JdbcDistributionStore database;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    private final java.util.function.LongSupplier clock;

    JdbcAccountStore(JdbcDistributionStore database, java.util.function.LongSupplier clock) {
        this.clock = clock;
        this.database = database;
    }

    public boolean setupComplete() {
        try (var conn = database.connection()) {
            return flag(conn, "SELECT completed FROM dist_auth_setup WHERE singleton_id = 1");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read setup status", e);
        }
    }

    public Optional<String> findActiveAccount(String email) {
        try (var conn = database.connection(); var stmt = conn.prepareStatement(
                "SELECT account_id FROM dist_accounts WHERE email = ? AND active AND NOT deleted")) {
            stmt.setString(1, normalizeEmail(email));
            try (var rows = stmt.executeQuery()) {
                return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to look up account", e);
        }
    }

    public Optional<String> verifyPassword(String email, String password) {
        try (var conn = database.connection()) {
            return authenticate(conn, email, password, false);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to verify local password", e);
        }
    }

    Optional<String> authenticate(Connection conn, String email, String password, boolean lock) throws SQLException {
        String sql = """
                SELECT account_id, password_hash FROM dist_accounts
                WHERE email = ? AND active AND NOT deleted AND password_hash IS NOT NULL
                """;
        try (var stmt = conn.prepareStatement(lock ? sql + " FOR UPDATE" : sql)) {
            stmt.setString(1, normalizeEmail(email));
            try (var rows = stmt.executeQuery()) {
                if (!rows.next()) {
                    encoder.matches(password, MissingUser.HASH);
                    return Optional.empty();
                }
                return encoder.matches(password, rows.getString(2)) ? Optional.of(rows.getString(1)) : Optional.empty();
            }
        }
    }

    public void saveProfile(String accountId, String firstName, String lastName) {
        database.transact("save account profile", conn -> {
            requireActiveAccount(conn, accountId);
            update(conn, "UPDATE dist_accounts SET first_name = ?, last_name = ? WHERE account_id = ?", firstName, lastName, accountId);
            audit(conn, clock.getAsLong(), accountId, "PROFILE_CHANGED", accountId);
            return null;
        });
    }

    public boolean changePassword(String accountId, String currentPassword, String replacement) {
        return database.changeAccess("change account password", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT password_hash FROM dist_accounts WHERE account_id = ? AND active AND NOT deleted FOR UPDATE
                    """)) {
                stmt.setString(1, accountId);
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next() || rows.getString(1) == null || !encoder.matches(currentPassword, rows.getString(1))) {
                        return false;
                    }
                }
            }
            update(conn, "UPDATE dist_accounts SET password_hash = ? WHERE account_id = ?", encoder.encode(replacement), accountId);
            audit(conn, clock.getAsLong(), accountId, "PASSWORD_CHANGED", accountId);
            return true;
        });
    }

    public boolean registrationEnabled() {
        try (var conn = database.connection()) {
            return flag(conn, "SELECT registration_enabled FROM dist_auth_settings WHERE singleton_id = 1");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read registration settings", e);
        }
    }

    public void setRegistrationEnabled(String actorId, boolean enabled) {
        database.transact("change registration settings", conn -> {
            lockAndCheckAdmin(conn, actorId);
            saveRegistrationSetting(conn, actorId, enabled);
            return null;
        });
    }

    void saveRegistrationSetting(Connection conn, String actorId, boolean enabled) throws SQLException {
        update(conn, "UPDATE dist_auth_settings SET registration_enabled = ? WHERE singleton_id = 1", enabled);
        audit(conn, clock.getAsLong(), actorId, "REGISTRATION_CHANGED", "registration");
    }

    /** Persist a session after authentication. The caller supplies digests, never cookie values. */
    public void saveSession(String accountId, String sessionHash, String csrfHash, long idleExpiresAt, long now) {
        database.transact("create browser session", conn -> {
            requireActiveAccount(conn, accountId);
            update(conn, "INSERT INTO dist_browser_sessions (session_hash, account_id, csrf_hash, idle_expires_at) VALUES (?, ?, ?, ?)",
                    sessionHash, accountId, csrfHash, idleExpiresAt);
            audit(conn, now, accountId, "SIGN_IN", accountId);
            return null;
        });
    }

    public Optional<String> sessionAccount(String sessionHash, long now) {
        try (var conn = database.connection(); var stmt = conn.prepareStatement("""
                SELECT a.account_id FROM dist_browser_sessions s JOIN dist_accounts a ON a.account_id = s.account_id
                WHERE s.session_hash = ? AND s.idle_expires_at > ? AND a.active AND NOT a.deleted
                """)) {
            stmt.setString(1, sessionHash);
            stmt.setLong(2, now);
            try (var rows = stmt.executeQuery()) {
                return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read browser session", e);
        }
    }

    /** The permission service checks the requested grants against the owner's permissions before issuance. */
    public Registration createRestrictedCredential(String accountId, String name, Set<String> permissions, Long expiresAt) {
        Set<String> grants = Set.copyOf(permissions);
        if (grants.isEmpty()) {
            throw new IllegalArgumentException("Restricted credentials require permissions");
        }
        var issued = new Registration(accountId, newId(), newId());
        String secretHash = encoder.encode(issued.clientSecret());
        return database.transact("create restricted credential", conn -> {
            requireActiveAccount(conn, accountId);
            long now = clock.getAsLong();
            update(conn, """
                    INSERT INTO dist_api_credentials
                        (client_id, account_id, name, secret_hash, active, scope_mode, credential_kind, issued_at, expires_at)
                    VALUES (?, ?, ?, ?, TRUE, 'RESTRICTED', 'ACCOUNT', ?, ?)
                    """, issued.clientId(), accountId, name, secretHash, now, expiresAt);
            for (String permission : grants) {
                update(conn, "INSERT INTO dist_credential_grants (client_id, permission_name) VALUES (?, ?)",
                        issued.clientId(), permission);
            }
            audit(conn, now, accountId, "CREDENTIAL_CREATED", issued.clientId());
            return issued;
        });
    }

    public Set<String> credentialGrants(String clientId) {
        try (var conn = database.connection(); var stmt = conn.prepareStatement(
                "SELECT permission_name FROM dist_credential_grants WHERE client_id = ?")) {
            stmt.setString(1, clientId);
            try (var rows = stmt.executeQuery()) {
                Set<String> grants = new HashSet<>();
                while (rows.next()) {
                    grants.add(rows.getString(1));
                }
                return Set.copyOf(grants);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read credential grants", e);
        }
    }

    static void requireActiveAccount(Connection conn, String accountId) throws SQLException {
        try (var stmt = conn.prepareStatement(
                "SELECT account_id FROM dist_accounts WHERE account_id = ? AND active AND NOT deleted FOR UPDATE")) {
            stmt.setString(1, accountId);
            try (var rows = stmt.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("Active account required");
                }
            }
        }
    }

    /** Remove at most one batch per table. The caller computes the audit cutoff from the configured retention. */
    public int cleanupExpired(long now, long auditCutoff, int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("Cleanup batch size must be positive");
        }
        return database.transact("clean expired authentication data", conn -> {
            int removed = 0;
            removed += deleteBatch(conn, "dist_browser_sessions", "session_hash", "idle_expires_at <= ?", now, batchSize);
            removed += deleteBatch(conn, "dist_resume_challenges", "challenge_hash",
                    "expires_at <= ? OR remember_hash IN (SELECT token_hash FROM dist_remember_credentials WHERE expires_at <= ?)",
                    now, batchSize, now);
            removed += deleteBatch(conn, "dist_remember_credentials", "token_hash",
                    "expires_at <= ? AND NOT EXISTS (SELECT 1 FROM dist_resume_challenges WHERE remember_hash = token_hash)",
                    now, batchSize);
            removed += deleteBatch(conn, "dist_github_attempts", "state_hash", "expires_at <= ?", now, batchSize);
            removed += deleteBatch(conn, "dist_access_tokens", "token_hash", "expires_at <= ?", now, batchSize);
            removed += deleteBatch(conn, "dist_auth_audit", "audit_id", "recorded_at < ?", auditCutoff, batchSize);
            return removed;
        });
    }

    private static int deleteBatch(Connection conn, String table, String key, String predicate, long cutoff,
                                    int limit, long... otherCutoffs) throws SQLException {
        String sql = "DELETE FROM " + table + " WHERE (" + predicate + ") AND " + key + " IN (SELECT " + key + " FROM " + table
                + " WHERE " + predicate + " ORDER BY " + key + " FETCH FIRST " + limit + " ROWS ONLY)";
        try (var stmt = conn.prepareStatement(sql)) {
            int parameter = 1;
            for (int copy = 0; copy < 2; copy++) {
                stmt.setLong(parameter++, cutoff);
                for (long value : otherCutoffs) stmt.setLong(parameter++, value);
            }
            return stmt.executeUpdate();
        }
    }

    public boolean revokeCredential(String accountId, String clientId) {
        return database.changeAccess("revoke personal credential", conn -> {
            int deleted = update(conn, """
                    DELETE FROM dist_api_credentials
                    WHERE account_id = ? AND client_id = ? AND credential_kind = 'ACCOUNT'
                    """, accountId, clientId);
            if (deleted == 0) {
                return false;
            }
            audit(conn, clock.getAsLong(), accountId, "CREDENTIAL_REVOKED", clientId);
            return true;
        });
    }

    /** Empty when another setup transaction already committed. */
    public Optional<Registration> createFirstAdmin(String email, String password, String firstName, String lastName) {
        return register(email, password, firstName, lastName, Role.ADMIN);
    }

    /** Empty when setup is incomplete or public registration is closed. */
    public Optional<Registration> registerMember(String email, String password, String firstName, String lastName) {
        return register(email, password, firstName, lastName, Role.MEMBER);
    }

    private Optional<Registration> register(String email, String password, String firstName, String lastName, Role role) {
        String normalized = normalizeEmail(email);
        if (normalized.isEmpty() || password.isBlank()) {
            throw new IllegalArgumentException("Email and password are required");
        }
        // Hash outside the transaction so the expensive work does not hold the database guard.
        var issued = new Registration(newId(), newId(), newId());
        String passwordHash = encoder.encode(password);
        String secretHash = encoder.encode(issued.clientSecret());
        return database.transact("register local account", conn -> {
            if (role == Role.ADMIN) {
                // Claim setup and create the account in one commit. A blocked contender rechecks the predicate.
                if (update(conn, "UPDATE dist_auth_setup SET completed = TRUE WHERE singleton_id = 1 AND completed = FALSE") == 0) {
                    return Optional.empty();
                }
            } else if (!flag(conn, "SELECT completed FROM dist_auth_setup WHERE singleton_id = 1")
                    || !flag(conn, "SELECT registration_enabled FROM dist_auth_settings WHERE singleton_id = 1 FOR UPDATE")) {
                return Optional.empty();
            }
            try {
                update(conn, """
                        INSERT INTO dist_accounts (account_id, email, first_name, last_name, password_hash, active, deleted)
                        VALUES (?, ?, ?, ?, ?, TRUE, FALSE)
                        """, issued.accountId(), normalized, firstName, lastName, passwordHash);
            } catch (SQLException e) {
                if ("23505".equals(e.getSQLState())) {
                    throw new EmailAlreadyUsed(e);
                }
                throw e;
            }
            update(conn, "INSERT INTO dist_account_roles (account_id, role_name) VALUES (?, ?)", issued.accountId(), role.name());
            long now = clock.getAsLong();
            update(conn, """
                    INSERT INTO dist_api_credentials
                        (client_id, account_id, name, secret_hash, active, scope_mode, credential_kind, issued_at)
                    VALUES (?, ?, 'Default API Credential', ?, TRUE, 'INHERIT_USER', 'ACCOUNT', ?)
                    """, issued.clientId(), issued.accountId(), secretHash, now);
            audit(conn, now, issued.accountId(), "ACCOUNT_CREATED", issued.accountId());
            audit(conn, now, issued.accountId(), "CREDENTIAL_CREATED", issued.clientId());
            return Optional.of(issued);
        });
    }

    public record User(String id, String email, String firstName, String lastName, boolean activated,
                       Set<String> authorities, boolean canResetPassword) { }

    public static final class Conflict extends IllegalStateException {
        public Conflict(String message) {
            super(message);
        }
    }

    private static final String USER_QUERY = """
            SELECT a.account_id, a.email, a.first_name, a.last_name, a.active, r.role_name, a.password_hash IS NOT NULL
            FROM dist_accounts a JOIN dist_account_roles r ON a.account_id = r.account_id WHERE NOT a.deleted
            """;

    private static User readUser(java.sql.ResultSet rows) throws SQLException {
        return new User(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4), rows.getBoolean(5),
                Set.of("ROLE_" + rows.getString(6)), rows.getBoolean(7));
    }

    public List<User> users(String actor) {
        return database.transact("list accounts", conn -> {
            lockAndCheckAdmin(conn, actor);
            try (var stmt = conn.prepareStatement(USER_QUERY + " ORDER BY a.email"); var rows = stmt.executeQuery()) {
                List<User> users = new ArrayList<>();
                while (rows.next()) {
                    users.add(readUser(rows));
                }
                return users;
            }
        });
    }

    public User editUser(String actor, String id, String first, String last, Role role, Boolean active, String password) {
        return database.changeAccess("edit account", conn -> {
            lockAndCheckAdmin(conn, actor);
            JdbcBrowserSessionStore.value(conn, "SELECT account_id FROM dist_accounts WHERE account_id = ? AND NOT deleted FOR UPDATE", id);
            User existing;
            try (var stmt = conn.prepareStatement(USER_QUERY + " AND a.account_id = ?")) {
                stmt.setString(1, id);
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next()) {
                        throw new NoSuchElementException("Account not found");
                    }
                    existing = readUser(rows);
                }
            }
            if (password != null && !existing.canResetPassword()) {
                throw new Conflict("This account signs in with GitHub and has no local password to reset.");
            }
            Role currentRole = Role.valueOf(existing.authorities().iterator().next().substring(5));
            if (password != null) {
                LocalPasswordPolicy.validate(password);
            }
            Role updatedRole = role == null ? currentRole : role;
            boolean activated = active == null ? existing.activated() : active;
            if (currentRole != updatedRole || existing.activated() != activated) {
                applyAccess(conn, actor, id, updatedRole, activated, false);
            }
            String firstName = first == null ? existing.firstName() : first;
            String lastName = last == null ? existing.lastName() : last;
            if (!firstName.equals(existing.firstName()) || !lastName.equals(existing.lastName())) {
                update(conn, "UPDATE dist_accounts SET first_name = ?, last_name = ? WHERE account_id = ?", firstName, lastName, id);
                audit(conn, clock.getAsLong(), actor, "PROFILE_CHANGED", id);
            }
            if (password != null) {
                update(conn, "UPDATE dist_accounts SET password_hash = ? WHERE account_id = ?", encoder.encode(password), id);
                audit(conn, clock.getAsLong(), actor, "PASSWORD_RESET", id);
            }
            return new User(id, existing.email(), firstName, lastName, activated, Set.of("ROLE_" + updatedRole.name()),
                    existing.canResetPassword());
        });
    }

    /** Change role and activation together. The caller and recovery invariant are checked under the same lock. */
    public void updateAccess(String actorId, String accountId, Role role, boolean active) {
        Objects.requireNonNull(role);
        mutateAccess(actorId, accountId, role, active, false);
    }

    public void deleteAccount(String actorId, String accountId) {
        mutateAccess(actorId, accountId, null, false, true);
    }

    private void mutateAccess(String actorId, String accountId, Role role, boolean active, boolean delete) {
        database.changeAccess("update account access", conn -> {
            lockAndCheckAdmin(conn, actorId);
            applyAccess(conn, actorId, accountId, role, active, delete);
            return null;
        });
    }

    private void applyAccess(Connection conn, String actorId, String accountId, Role role, boolean active,
                                    boolean delete) throws SQLException {
        if (actorId.equals(accountId)) {
            if (!hasAdmin(conn, ACTIVE_ADMINS + " AND a.password_hash IS NOT NULL AND a.account_id <> ?", actorId)) {
                throw new Conflict("At least one active local-password administrator is required");
            }
            throw new IllegalArgumentException("Administrators cannot change their own access");
        }
        if (update(conn, "UPDATE dist_accounts SET active = ?, deleted = ? WHERE account_id = ? AND NOT deleted",
                active, delete, accountId) == 0) {
            throw new NoSuchElementException("Account not found");
        }
        update(conn, "DELETE FROM dist_account_roles WHERE account_id = ?", accountId);
        if (!active) {
            update(conn, "DELETE FROM dist_browser_sessions WHERE account_id = ?", accountId);
            update(conn, "DELETE FROM dist_remember_credentials WHERE account_id = ?", accountId);
            update(conn, "DELETE FROM dist_access_tokens WHERE client_id IN (SELECT client_id FROM dist_api_credentials WHERE account_id = ?)", accountId);
        }
        if (!delete) {
            update(conn, "INSERT INTO dist_account_roles (account_id, role_name) VALUES (?, ?)", accountId, role.name());
        }
        if (!hasAdmin(conn, ACTIVE_ADMINS + " AND a.password_hash IS NOT NULL")) {
            throw new Conflict("At least one active local-password administrator is required");
        }
        audit(conn, clock.getAsLong(), actorId, delete ? "ACCOUNT_DELETED" : "ACCESS_CHANGED", accountId);
    }

    static void lockAndCheckAdmin(Connection conn, String actorId) throws SQLException {
        flag(conn, "SELECT completed FROM dist_auth_setup WHERE singleton_id = 1 FOR UPDATE");
        if (!hasAdmin(conn, ACTIVE_ADMINS + " AND a.account_id = ?", actorId)) {
            throw new SecurityException("An active administrator is required");
        }
    }

    private static String normalizeEmail(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }

    static boolean flag(Connection conn, String sql) throws SQLException {
        try (var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
            if (!rows.next()) {
                throw new SQLException("Missing authentication state row");
            }
            return rows.getBoolean(1);
        }
    }

    private static boolean hasAdmin(Connection conn, String sql, String... values) throws SQLException {
        try (var stmt = conn.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                stmt.setString(i + 1, values[i]);
            }
            try (var rows = stmt.executeQuery()) {
                rows.next();
                return rows.getLong(1) > 0;
            }
        }
    }

    static void audit(Connection conn, long now, String actor, String action, String target) throws SQLException {
        update(conn, """
                INSERT INTO dist_auth_audit (recorded_at, actor_id, action_name, target_id, outcome)
                VALUES (?, ?, ?, ?, 'SUCCESS')
                """, now, actor, action, target);
    }

    static int update(Connection conn, String sql, Object... values) throws SQLException {
        try (var stmt = conn.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                stmt.setObject(i + 1, values[i]);
            }
            return stmt.executeUpdate();
        }
    }
}
