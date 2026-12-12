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
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

import org.citrusframework.distribution.config.DistributionJson;
import tools.jackson.core.type.TypeReference;

import static org.citrusframework.distribution.store.JdbcAccountStore.audit;
import static org.citrusframework.distribution.store.JdbcAccountStore.update;

public final class JdbcProviderStore {
    public record Settings(boolean enabled, long generation, String clientId, String encryptedSecret, List<String> organizations) {
        @Override public String toString() { return "GitHub settings"; }
    }
    public record Attempt(long generation, boolean remember) { }
    private final JdbcDistributionStore database;
    private final LongSupplier clock;

    public JdbcProviderStore(JdbcDistributionStore database, LongSupplier clock) {
        this.database = database;
        this.clock = clock;
    }

    private static Settings read(Connection conn, boolean lock) throws SQLException {
        String sql = """
                SELECT github_enabled,github_generation,github_client_id,github_encrypted_secret,github_allowed_organizations
                FROM dist_auth_settings WHERE singleton_id=1
                """;
        try (var stmt = conn.prepareStatement(lock ? sql + " FOR UPDATE" : sql); var rows = stmt.executeQuery()) {
            if (!rows.next()) {
                throw new SQLException("Missing settings");
            }
            String organizations = rows.getString(5);
            return new Settings(rows.getBoolean(1), rows.getLong(2), rows.getString(3), rows.getString(4), organizations == null
                    ? List.of() : DistributionJson.fromJson(organizations, new TypeReference<List<String>>() { }));
        }
    }

    public Settings read() {
        return database.transact("read GitHub provider", conn -> read(conn, false));
    }

    public Settings save(String actor, UnaryOperator<Settings> merge) {
        return database.transact("save GitHub provider", conn -> {
            JdbcAccountStore.lockAndCheckAdmin(conn, actor);
            var previous = read(conn, true);
            var next = merge.apply(previous);
            update(conn, """
                    UPDATE dist_auth_settings SET github_enabled=?,github_generation=?,github_client_id=?,github_encrypted_secret=?,
                    github_allowed_organizations=? WHERE singleton_id=1
                    """, next.enabled(), previous.generation() + 1, next.clientId(), next.encryptedSecret(), DistributionJson.toJson(next.organizations()));
            update(conn, "DELETE FROM dist_github_attempts");
            audit(conn, clock.getAsLong(), actor, "PROVIDER_CHANGED", "github");
            return next;
        });
    }

    public void begin(String state, String browser, long generation, boolean remember, long lifetime) {
        database.transact("start GitHub sign-in", conn -> {
            var settings = read(conn, true);
            checkGeneration(settings, generation);
            long now = clock.getAsLong();
            update(conn, "DELETE FROM dist_github_attempts WHERE expires_at<=?", now);
            update(conn, "INSERT INTO dist_github_attempts VALUES (?,?,?,?,?)", state, browser, generation, remember, now + lifetime);
            return null;
        });
    }

    public Attempt consume(String state, String browser) {
        return database.transact("consume GitHub callback", conn -> {
            var settings = read(conn, true);
            try (var stmt = conn.prepareStatement("""
                    SELECT generation,remember_browser FROM dist_github_attempts WHERE state_hash=? AND browser_hash=? AND expires_at>?
                    """)) {
                stmt.setString(1, state);
                stmt.setString(2, browser);
                stmt.setLong(3, clock.getAsLong());
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next()) {
                        throw new JdbcBrowserSessionStore.Forbidden();
                    }
                    var attempt = new Attempt(rows.getLong(1), rows.getBoolean(2));
                    checkGeneration(settings, attempt.generation());
                    update(conn, "DELETE FROM dist_github_attempts WHERE state_hash=?", state);
                    return attempt;
                }
            }
        });
    }

    private static void checkGeneration(Settings settings, long generation) {
        if (!settings.enabled() || settings.generation() != generation) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
    }

    public void complete(long generation, String subject, String email, String displayName, String session, String csrf,
                         String remember, long idle, long persistent, String oldSession, String oldRemember) {
        database.changeAccess("complete GitHub login", conn -> {
            checkGeneration(read(conn, true), generation);
            if (!JdbcAccountStore.flag(conn, "SELECT completed FROM dist_auth_setup WHERE singleton_id=1")) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            String address = email.strip().toLowerCase(Locale.ROOT);
            String account = JdbcBrowserSessionStore.value(conn,
                    "SELECT account_id FROM dist_provider_identities WHERE provider_name='github' AND subject_id=?", subject);
            String owner = JdbcBrowserSessionStore.value(conn, "SELECT account_id FROM dist_accounts WHERE email=?", address);
            if (owner != null && !owner.equals(account)) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            long now = clock.getAsLong();
            if (account == null) {
                account = UUID.randomUUID().toString();
                String[] names = displayName.strip().split(" ", 2);
                update(conn, """
                        INSERT INTO dist_accounts (account_id,email,first_name,last_name,active,deleted) VALUES (?,?,?,?,TRUE,FALSE)
                        """, account, address, names[0], names.length == 2 ? names[1] : "");
                update(conn, "INSERT INTO dist_provider_identities VALUES ('github',?,?)", subject, account);
                update(conn, "INSERT INTO dist_account_roles VALUES (?,'MEMBER')", account);
                audit(conn, now, account, "ACCOUNT_CREATED", account);
            } else if (update(conn, "UPDATE dist_accounts SET email=? WHERE account_id=? AND active AND NOT deleted", address, account) != 1) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            JdbcBrowserSessionStore.replaceBrowser(conn, oldSession, oldRemember);
            if (remember != null) {
                update(conn, "INSERT INTO dist_remember_credentials VALUES (?,?,?)", remember, account, now + persistent);
            }
            JdbcBrowserSessionStore.open(conn, account, session, csrf, remember, now, idle);
            return null;
        });
    }
}
