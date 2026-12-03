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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.LongSupplier;

import static org.citrusframework.distribution.store.JdbcAccountStore.audit;
import static org.citrusframework.distribution.store.JdbcAccountStore.update;

/** Stores digests of browser credentials. Session mutations serialize against account deactivation. */
public final class JdbcBrowserSessionStore {
    public record Account(String id, String email, String firstName, String lastName, boolean activated,
                          Set<String> authorities, boolean canChangePassword, String csrfToken, @com.fasterxml.jackson.annotation.JsonIgnore long idleExpiresAt) {
        @Override
        public String toString() {
            return "Account[id=" + id + "]";
        }
    }

    public static final class Unauthorized extends RuntimeException { }
    public static final class Forbidden extends RuntimeException { }

    private final JdbcDistributionStore database;
    private final LongSupplier clock;

    public JdbcBrowserSessionStore(JdbcDistributionStore database, LongSupplier clock) {
        this.database = database;
        this.clock = clock;
    }

    public void login(String email, String password, String session, String csrf, String remember,
                      String previousSession, String previousRemember, long idleMillis, long rememberMillis) {
        database.changeAccess("sign in", conn -> {
            String account = database.accounts().authenticate(conn, email, password, true).orElseThrow(Unauthorized::new);
            replaceBrowser(conn, previousSession, previousRemember);
            long now = clock.getAsLong();
            if (remember != null) {
                update(conn, "INSERT INTO dist_remember_credentials (token_hash, account_id, expires_at) VALUES (?, ?, ?)",
                        remember, account, now + rememberMillis);
            }
            open(conn, account, session, csrf, remember, now, idleMillis);
            return null;
        });
    }

    static void replaceBrowser(Connection conn, String previousSession, String previousRemember) throws SQLException {
        String linked = value(conn, "SELECT remember_hash FROM dist_browser_sessions WHERE session_hash = ?", previousSession);
        update(conn, "DELETE FROM dist_browser_sessions WHERE session_hash = ?", previousSession);
        revokeRemember(conn, linked);
        if (previousRemember != null && !previousRemember.equals(linked)) {
            revokeRemember(conn, previousRemember);
        }
    }

    static void open(Connection conn, String account, String session, String csrf, String remember,
                             long now, long idleMillis) throws SQLException {
        update(conn, """
                INSERT INTO dist_browser_sessions (session_hash, account_id, csrf_hash, idle_expires_at, remember_hash)
                VALUES (?, ?, ?, ?, ?)
                """, session, account, csrf, now + idleMillis, remember);
        audit(conn, now, account, "SIGN_IN", account);
    }

    public Account current(String session, String csrfToken) {
        return database.transact("read current account", conn -> {
            try (var stmt = conn.prepareStatement("""
                    SELECT a.account_id, a.email, a.first_name, a.last_name, a.password_hash IS NOT NULL, r.role_name, s.idle_expires_at
                    FROM dist_browser_sessions s JOIN dist_accounts a ON a.account_id = s.account_id
                    JOIN dist_account_roles r ON r.account_id = a.account_id
                    WHERE s.session_hash = ? AND s.idle_expires_at > ? AND a.active AND NOT a.deleted
                    """)) {
                stmt.setString(1, session);
                stmt.setLong(2, clock.getAsLong());
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next()) {
                        throw new Unauthorized();
                    }
                    String id = rows.getString(1);
                    String email = rows.getString(2);
                    String first = rows.getString(3);
                    String last = rows.getString(4);
                    boolean local = rows.getBoolean(5);
                    long deadline = rows.getLong(7);
                    Set<String> roles = new LinkedHashSet<>();
                    do {
                        roles.add("ROLE_" + rows.getString(6));
                    } while (rows.next());
                    return new Account(id, email, first, last, true, roles, local, csrfToken, deadline);
                }
            }
        });
    }

    public void activityOrLogout(String session, String csrf, long idleMillis, boolean logout) {
        database.changeAccess(logout ? "sign out" : "record activity", conn -> {
            String account = authorizedMutation(conn, session, csrf);
            long now = clock.getAsLong();
            if (logout) {
                String remember = value(conn, "SELECT remember_hash FROM dist_browser_sessions WHERE session_hash = ?", session);
                update(conn, "DELETE FROM dist_browser_sessions WHERE session_hash = ?", session);
                revokeRemember(conn, remember);
                audit(conn, now, account, "SIGN_OUT", account);
            } else {
                update(conn, "UPDATE dist_browser_sessions SET idle_expires_at = ? WHERE session_hash = ?", now + idleMillis, session);
            }
            return null;
        });
    }

    private String authorizedMutation(Connection conn, String session, String csrf) throws SQLException {
        String account = lockOwner(conn, session, false);
        long now = clock.getAsLong();
        String expected = value(conn, """
                SELECT csrf_hash FROM dist_browser_sessions WHERE session_hash = ? AND idle_expires_at > ?
                """, session, now);
        if (account == null || expected == null) {
            throw new Unauthorized();
        }
        if (csrf == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                csrf.getBytes(StandardCharsets.US_ASCII))) {
            throw new Forbidden();
        }
        return account;
    }

    public void changeRegistration(String session, String csrf, boolean enabled) {
        database.transact("change registration policy", conn -> {
            JdbcAccountStore.flag(conn, "SELECT registration_enabled FROM dist_auth_settings WHERE singleton_id=1 FOR UPDATE");
            String actor = authorizedMutation(conn, session, csrf);
            if (value(conn, "SELECT account_id FROM dist_account_roles WHERE account_id = ? AND role_name = 'ADMIN'", actor) == null) {
                throw new Forbidden();
            }
            database.accounts().saveRegistrationSetting(conn, actor, enabled);
            return null;
        });
    }

    private static void revokeRemember(Connection conn, String remember) throws SQLException {
        if (remember != null) {
            update(conn, "DELETE FROM dist_browser_sessions WHERE remember_hash = ?", remember);
            update(conn, "DELETE FROM dist_remember_credentials WHERE token_hash = ?", remember);
        }
    }

    public boolean prepareResume(String remember, String challenge, long lifetime) {
        return database.transact("check remembered browser", conn -> {
            String account = lockOwner(conn, remember, true);
            long now = clock.getAsLong();
            if (account == null || !rememberValid(conn, remember, now)) {
                return false;
            }
            update(conn, "DELETE FROM dist_resume_challenges WHERE remember_hash = ? AND expires_at <= ?", remember, now);
            update(conn, "INSERT INTO dist_resume_challenges (challenge_hash, remember_hash, expires_at) VALUES (?, ?, ?)",
                    challenge, remember, now + lifetime);
            return true;
        });
    }

    public void resume(String remember, String challenge, String session, String csrf, long idleMillis) {
        consumeRememberChallenge(remember, challenge, session, csrf, idleMillis);
    }

    public void signOutRemembered(String remember, String challenge) {
        consumeRememberChallenge(remember, challenge, null, null, 0);
    }

    private void consumeRememberChallenge(String remember, String challenge, String session, String csrf, long idleMillis) {
        database.changeAccess("consume remembered browser challenge", conn -> {
            String account = lockOwner(conn, remember, true);
            long now = clock.getAsLong();
            if (account == null || !rememberValid(conn, remember, now)) {
                throw new Unauthorized();
            }
            if (update(conn, """
                    DELETE FROM dist_resume_challenges WHERE challenge_hash = ? AND remember_hash = ? AND expires_at > ?
                    """, challenge, remember, now) != 1) {
                throw new Forbidden();
            }
            update(conn, "DELETE FROM dist_resume_challenges WHERE remember_hash = ?", remember);
            if (session == null) {
                revokeRemember(conn, remember);
                audit(conn, now, account, "SIGN_OUT", account);
            } else {
                update(conn, "DELETE FROM dist_browser_sessions WHERE remember_hash = ?", remember);
                open(conn, account, session, csrf, remember, now, idleMillis);
            }
            return null;
        });
    }

    private static boolean rememberValid(Connection conn, String remember, long now) throws SQLException {
        return value(conn, "SELECT account_id FROM dist_remember_credentials WHERE token_hash = ? AND expires_at > ?", remember, now) != null;
    }

    private static String lockOwner(Connection conn, String digest, boolean remember) throws SQLException {
        String lookup = remember ? "SELECT account_id FROM dist_remember_credentials WHERE token_hash = ?"
                : "SELECT account_id FROM dist_browser_sessions WHERE session_hash = ?";
        return value(conn, "SELECT account_id FROM dist_accounts WHERE active AND NOT deleted AND account_id = ("
                + lookup + ") FOR UPDATE", digest);
    }

    static String value(Connection conn, String sql, Object... values) throws SQLException {
        try (var stmt = conn.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                stmt.setObject(i + 1, values[i]);
            }
            try (var rows = stmt.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }
}
