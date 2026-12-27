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

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.citrusframework.distribution.auth.AccountService;
import org.citrusframework.distribution.auth.InvalidAccountField;
import org.citrusframework.distribution.auth.SessionService;
import org.citrusframework.distribution.model.AgentPoolRecord;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

abstract class AccountStoreContract {
    abstract String url();
    abstract String username();
    abstract String password();

    private JdbcDistributionStore open() {
        var store = new JdbcDistributionStore(url(), username(), password());
        store.initialize();
        return store;
    }

    @Test
    void onlyOneConcurrentFirstAdminCommitsAndSurvivesRestart() throws Exception {
        try (var first = open(); var second = open(); var executor = Executors.newFixedThreadPool(2)) {
            var barrier = new CyclicBarrier(2);
            var left = executor.submit(attempt(first.accounts(), barrier, "Alice@example.org"));
            var right = executor.submit(attempt(second.accounts(), barrier, "Bob@example.org"));
            assertThat(List.of(left.get(30, TimeUnit.SECONDS), right.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        try (var restarted = open()) {
            assertThat(restarted.accounts().setupComplete()).isTrue();
            assertThat(restarted.accounts().createFirstAdmin("third@example.org", "unused-password", "", ""))
                    .isEmpty();
            assertThat(count("SELECT COUNT(*) FROM dist_accounts WHERE active AND NOT deleted AND password_hash IS NOT NULL")).isOne();
            assertThat(count("SELECT COUNT(*) FROM dist_account_roles WHERE role_name = 'ADMIN'")).isOne();
            assertThat(count("SELECT COUNT(*) FROM dist_api_credentials WHERE active AND expires_at IS NULL AND scope_mode = 'INHERIT_USER' AND name = 'Default API Credential'")).isOne();
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit")).isEqualTo(2);
        }
    }

    @Test
    void accountAuditsUseCoordinatorTimeAndRetentionPreservesTheBoundary() throws Exception {
        var clock = new AtomicLong(1000);
        try (var store = new JdbcDistributionStore(url(), username(), password(), ConnectionPoolSettings.DEFAULT, clock::get)) {
            store.initialize();
            var account = store.accounts().createFirstAdmin("clock@example.org", "first-password", "", "").orElseThrow();
            clock.set(2000);
            store.accounts().setRegistrationEnabled(account.accountId(), false);
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit WHERE recorded_at = 1000")).isEqualTo(2);
            store.accounts().cleanupExpired(3000, 2000, 100);
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit")).isOne();
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit WHERE recorded_at = 2000")).isOne();
        }
    }

    private Callable<Boolean> attempt(JdbcAccountStore accounts, CyclicBarrier barrier, String email) {
        return () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return accounts.createFirstAdmin(email, "first-password", "First", "Admin").isPresent();
        };
    }

    @Test
    void auditFailureRollsBackAndSetupCanBeRetriedAfterRestart() throws Exception {
        try (var store = open()) {
            execute("ALTER TABLE dist_auth_audit ADD CONSTRAINT fail_credential_audit CHECK (action_name <> 'CREDENTIAL_CREATED')");
            assertThatThrownBy(() -> store.accounts().createFirstAdmin("Admin@example.org", "test-password", "", ""))
                    .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(SQLException.class);
            assertThat(store.accounts().setupComplete()).isFalse();
            for (String table : List.of("dist_accounts", "dist_account_roles", "dist_api_credentials", "dist_auth_audit")) {
                assertThat(count("SELECT COUNT(*) FROM " + table)).as(table).isZero();
            }
            execute("ALTER TABLE dist_auth_audit DROP CONSTRAINT fail_credential_audit");
        }
        try (var restarted = open()) {
            var issued = restarted.accounts().createFirstAdmin("Admin@example.org", "test-password", "", "").orElseThrow();
            assertThat(issued.toString()).doesNotContain(issued.clientSecret());
            try (var conn = restarted.connection(); var stmt = conn.prepareStatement("""
                    SELECT a.password_hash, c.secret_hash FROM dist_accounts a
                    JOIN dist_api_credentials c ON a.account_id = c.account_id WHERE c.client_id = ?
                    """)) {
                stmt.setString(1, issued.clientId());
                try (var rows = stmt.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    var encoder = new BCryptPasswordEncoder();
                    assertThat(encoder.matches("test-password", rows.getString(1))).isTrue();
                    assertThat(encoder.matches(issued.clientSecret(), rows.getString(2))).isTrue();
                }
            }
            assertThat(count("SELECT COUNT(*) FROM dist_accounts WHERE email = 'admin@example.org'")).isOne();
            assertThat(restarted.accounts().setupComplete()).isTrue();
        }
    }

    @Test
    void reservedEmailCannotBeReusedAndRegistrationPolicySurvivesRestart() throws Exception {
        try (var store = open()) {
            var accounts = store.accounts();
            var admin = accounts.createFirstAdmin("owner@example.org", "test-password", "", "").orElseThrow();
            var member = accounts.registerMember("Member@example.org", "test-password", "", "").orElseThrow();
            assertThat(accounts.findActiveAccount("MEMBER@example.org")).contains(member.accountId());
            accounts.deleteAccount(admin.accountId(), member.accountId());
            assertThat(accounts.findActiveAccount("member@example.org")).isEmpty();
            for (String email : List.of("Member@example.org", "MEMBER@example.org")) {
                assertThatThrownBy(() -> accounts.registerMember(email, "test-password", "", ""))
                        .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(SQLException.class);
            }
            assertThat(count("SELECT COUNT(*) FROM dist_accounts")).isEqualTo(2);
            accounts.setRegistrationEnabled(admin.accountId(), false);
        }
        try (var restarted = open()) {
            assertThat(restarted.accounts().registrationEnabled()).isFalse();
            assertThat(restarted.accounts().registerMember("next@example.org", "test-password", "", "")).isEmpty();
        }
    }

    @Test
    void concurrentAdminDemotionsPreserveAnActiveLocalAdministrator() throws Exception {
        try (var store = open(); var executor = Executors.newFixedThreadPool(2)) {
            var accounts = store.accounts();
            var alice = accounts.createFirstAdmin("alice@example.org", "test-password", "", "").orElseThrow();
            var bob = accounts.registerMember("bob@example.org", "test-password", "", "").orElseThrow();
            accounts.updateAccess(alice.accountId(), bob.accountId(), JdbcAccountStore.Role.ADMIN, true);
            var barrier = new CyclicBarrier(2);
            var first = executor.submit(demote(accounts, barrier, alice.accountId(), bob.accountId()));
            var second = executor.submit(demote(accounts, barrier, bob.accountId(), alice.accountId()));
            assertThat(List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(count("SELECT COUNT(*) FROM dist_account_roles WHERE role_name = 'ADMIN'")).isOne();
        }
    }

    private Callable<Boolean> demote(JdbcAccountStore accounts, CyclicBarrier barrier, String actor, String target) {
        return () -> {
            barrier.await(10, TimeUnit.SECONDS);
            try {
                accounts.updateAccess(actor, target, JdbcAccountStore.Role.MEMBER, true);
                return true;
            } catch (SecurityException lostAuthority) {
                return false;
            }
        };
    }

    @Test
    void githubAdministratorCannotRemoveLastLocalAdministrator() throws Exception {
        try (var store = open()) {
            var accounts = store.accounts();
            var local = accounts.createFirstAdmin("local@example.org", "test-password", "", "").orElseThrow();
            execute("INSERT INTO dist_accounts (account_id,email,first_name,last_name,active,deleted) "
                    + "VALUES ('github','github@example.org','','',TRUE,FALSE)");
            execute("INSERT INTO dist_provider_identities VALUES ('github','1234','github')");
            accounts.updateAccess(local.accountId(), "github", JdbcAccountStore.Role.ADMIN, true);
            assertThatThrownBy(() -> accounts.deleteAccount("github", local.accountId()))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("local-password");
            assertThat(accounts.findActiveAccount("local@example.org")).contains(local.accountId());
            assertThat(count("SELECT COUNT(*) FROM dist_account_roles WHERE role_name = 'ADMIN'")).isEqualTo(2);
        }
    }

    @Test
    void credentialDeletionCascadesWithoutErasingAuditHistory() throws Exception {
        try (var store = open()) {
            var accounts = store.accounts();
            var local = accounts.createFirstAdmin("owner@example.org", "test-password", "", "").orElseThrow();
            execute("INSERT INTO dist_access_tokens SELECT 'digest',client_id,100 FROM dist_api_credentials");
            assertThat(accounts.revokeCredential("other", local.clientId())).isFalse();
            assertThat(count("SELECT COUNT(*) FROM dist_access_tokens")).isOne();
            assertThat(accounts.revokeCredential(local.accountId(), local.clientId())).isTrue();
            assertThat(count("SELECT COUNT(*) FROM dist_access_tokens")).isZero();
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit")).isEqualTo(3);
        }
    }

    @Test
    void sessionsAndAuditExpireInBatchesWithoutExtendingIdleTime() throws Exception {
        try (var store = open()) {
            var accounts = store.accounts();
            var owner = accounts.createFirstAdmin("owner@example.org", "test-password", "", "").orElseThrow();
            accounts.saveSession(owner.accountId(), "session-a", "csrf-a", 10, 0);
            accounts.saveSession(owner.accountId(), "session-b", "csrf-b", 10, 0);
            accounts.saveSession(owner.accountId(), "session-c", "csrf-c", 20, 0);
            assertThat(accounts.sessionAccount("session-a", 9)).contains(owner.accountId());
            assertThat(accounts.sessionAccount("session-a", 10)).isEmpty();
            accounts.cleanupExpired(10, 1, 1);
            assertThat(count("SELECT COUNT(*) FROM dist_browser_sessions")).isEqualTo(2);
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit WHERE recorded_at = 0")).isEqualTo(2);
            accounts.cleanupExpired(10, 1, 1);
            assertThat(count("SELECT COUNT(*) FROM dist_browser_sessions")).isOne();
            assertThat(accounts.sessionAccount("session-c", 10)).contains(owner.accountId());
        }
    }

    @Test
    void restrictedCredentialAndGrantsCommitAndRevokeTogether() throws Exception {
        try (var store = open()) {
            var accounts = store.accounts();
            var owner = accounts.createFirstAdmin("owner@example.org", "test-password", "", "").orElseThrow();
            var permissions = Set.of("runs.read", "runs.submit");
            var issued = accounts.createRestrictedCredential(owner.accountId(), "Build", permissions, null);
            assertThat(issued.accountId()).isEqualTo(owner.accountId());
            try (var conn = DriverManager.getConnection(url(), username(), password());
                 var stmt = conn.prepareStatement("SELECT account_id, scope_mode FROM dist_api_credentials WHERE client_id=?")) {
                stmt.setString(1, issued.clientId());
                try (var rows = stmt.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo(owner.accountId());
                    assertThat(rows.getString(2)).isEqualTo("RESTRICTED");
                }
            }
            assertThat(accounts.credentialGrants(issued.clientId())).isEqualTo(permissions);
            assertThat(accounts.revokeCredential(owner.accountId(), issued.clientId())).isTrue();
            assertThat(accounts.credentialGrants(issued.clientId())).isEmpty();
        }
    }

    @Test
    void accountServiceAppliesLocalPasswordAndProfileRules() throws Exception {
        try (var store = open()) {
            var accounts = new AccountService(store.accounts());
            var admin = accounts.createInitialAdmin("owner@example.org", "Fixture-Admin-1234", null, null).orElseThrow();
            var member = accounts.registerMember("Member@example.org", "Original-Member-12", null, null).orElseThrow();
            assertThatThrownBy(() -> accounts.registerMember("other@example.org", "alllowercase123!", "", ""))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> accounts.changePassword(member.accountId(), "Original-Member-12", "NoSymbolsHere123"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> accounts.editUser(admin.accountId(), member.accountId(), null, null, null, null, "Short1!"))
                    .isInstanceOf(IllegalArgumentException.class);
            for (String valid : List.of("Äpfel-überall４２!", "Aa1!" + "🍋".repeat(17))) {
                var email = "boundary" + valid.length() + "@example.org";
                assertThat(accounts.registerMember(email, valid, "", "")).isPresent();
                assertThat(accounts.verifyPassword(email, valid)).isPresent();
            }
            accounts.saveProfile(member.accountId(), "First", "Last");
            assertThat(count("SELECT COUNT(*) FROM dist_accounts WHERE first_name = 'First' AND last_name = 'Last'")).isOne();
            assertThat(accounts.changePassword(member.accountId(), "incorrect", "Changed-Member-1234")).isFalse();
            assertThat(accounts.changePassword(member.accountId(), "Original-Member-12", "Changed-Member-1234")).isTrue();
            assertThat(accounts.verifyPassword("MEMBER@example.org", "Original-Member-12")).isEmpty();
            assertThat(accounts.verifyPassword("MEMBER@example.org", "Changed-Member-1234")).contains(member.accountId());
            accounts.updateAccess(admin.accountId(), member.accountId(), JdbcAccountStore.Role.MAINTAINER, false);
            assertThat(accounts.verifyPassword("member@example.org", "Changed-Member-1234")).isEmpty();
            accounts.deleteAccount(admin.accountId(), member.accountId());
        }
    }

    @Test
    void rememberedBrowserSurvivesRestartAndConcurrentResumeCommitsOnce() throws Exception {
        var now = new AtomicLong(1000);
        SessionService.Credentials original;
        SessionService.Credentials other;
        try (var store = open()) {
            store.accounts().createFirstAdmin("owner@example.org", "test-password", "", "").orElseThrow();
            var service = new SessionService(new JdbcBrowserSessionStore(store, now::get));
            original = service.login("owner@example.org", "test-password", true, null, null);
            other = service.login("owner@example.org", "test-password", true, null, null);
        }
        try (var restarted = open(); var executor = Executors.newFixedThreadPool(2)) {
            var service = new SessionService(new JdbcBrowserSessionStore(restarted, now::get));
            now.addAndGet(Duration.ofMinutes(30).toMillis());
            assertThatThrownBy(() -> service.account(original.session())).isInstanceOf(JdbcBrowserSessionStore.Unauthorized.class);
            String challenge = service.prepareResume(original.remember());
            assertThatThrownBy(() -> service.resume(other.remember(), challenge)).isInstanceOf(JdbcBrowserSessionStore.Forbidden.class);
            var barrier = new CyclicBarrier(2);
            Callable<String> resume = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                try {
                    return service.resume(original.remember(), challenge);
                } catch (JdbcBrowserSessionStore.Forbidden consumed) {
                    return "";
                }
            };
            var first = executor.submit(resume);
            var second = executor.submit(resume);
            var results = List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
            assertThat(results).containsOnlyOnce("");
            String fresh = results.stream().filter(result -> !result.isEmpty()).findFirst().orElseThrow();
            String csrf = service.account(fresh).csrfToken();
            execute("ALTER TABLE dist_auth_audit ADD CONSTRAINT reject_logout CHECK (action_name <> 'SIGN_OUT')");
            assertThatThrownBy(() -> service.logout(fresh, csrf)).isInstanceOf(IllegalStateException.class);
            assertThat(service.account(fresh).csrfToken()).isEqualTo(csrf);
            execute("ALTER TABLE dist_auth_audit DROP CONSTRAINT reject_logout");
            service.logout(fresh, csrf);
            assertThat(service.prepareResume(original.remember())).isNull();
            now.set(1000 + Duration.ofDays(29).toMillis());
            String nextChallenge = service.prepareResume(other.remember());
            assertThat(service.resume(other.remember(), nextChallenge)).isNotBlank();
            now.set(1000 + Duration.ofDays(30).toMillis() - 1);
            String lastChallenge = service.prepareResume(other.remember());
            now.incrementAndGet();
            assertThatThrownBy(() -> service.resume(other.remember(), lastChallenge))
                    .isInstanceOf(JdbcBrowserSessionStore.Unauthorized.class);
            assertThat(service.prepareResume(other.remember())).isNull();
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit WHERE action_name = 'SIGN_OUT'")).isOne();
        }
    }

    @Test
    void passwordLoginRotationAndDeactivationInvalidateBrowserCredentials() throws Exception {
        var now = new AtomicLong(1000);
        try (var store = open()) {
            var admin = store.accounts().createFirstAdmin("admin@example.org", "test-password", "", "").orElseThrow();
            var member = store.accounts().registerMember("member@example.org", "test-password", "", "").orElseThrow();
            var service = new SessionService(new JdbcBrowserSessionStore(store, now::get));
            var first = service.login("member@example.org", "test-password", true, null, null);
            String challenge = service.prepareResume(first.remember());
            now.addAndGet(Duration.ofMinutes(5).toMillis());
            assertThatThrownBy(() -> service.resume(first.remember(), challenge)).isInstanceOf(JdbcBrowserSessionStore.Forbidden.class);
            var next = service.login("member@example.org", "test-password", true, first.session(), first.remember());
            assertThat(service.prepareResume(first.remember())).isNull();
            assertThatThrownBy(() -> service.account(first.session())).isInstanceOf(JdbcBrowserSessionStore.Unauthorized.class);
            String pending = service.prepareResume(next.remember());
            store.accounts().updateAccess(admin.accountId(), member.accountId(), JdbcAccountStore.Role.MEMBER, false);
            assertThatThrownBy(() -> service.account(next.session())).isInstanceOf(JdbcBrowserSessionStore.Unauthorized.class);
            assertThatThrownBy(() -> service.resume(next.remember(), pending)).isInstanceOf(JdbcBrowserSessionStore.Unauthorized.class);
            assertThatThrownBy(() -> service.login("member@example.org", "test-password", false, null, null))
                    .isInstanceOf(JdbcBrowserSessionStore.Unauthorized.class);
        }
    }

    @Test
    void autoscalerKeyResolvesToItsPoolsUntilRevoked() throws Exception {
        var clock = new AtomicLong(1000);
        try (var store = open()) {
            var admin = store.accounts().createFirstAdmin("admin@example.org", "test-password", "", "").orElseThrow();
            addPool(store, "first");
            addPool(store, "second");
            var keys = new JdbcAutoscalerKeyStore(store, clock::get);
            String id = keys.issue(admin.accountId(), " Cluster ", Set.of("first", "second"), "ctas_abcdefgh", "a".repeat(64));

            assertThat(keys.resolve("a".repeat(64)))
                    .isEqualTo(new JdbcAutoscalerKeyStore.Identity(id, Set.of("first", "second")));
            assertThatThrownBy(() -> keys.resolve("b".repeat(64))).isInstanceOf(JdbcBrowserSessionStore.Unauthorized.class);
            assertThat(keys.list(admin.accountId())).containsExactly(new JdbcAutoscalerKeyStore.Metadata(id, "Cluster",
                    "ctas_abcdefgh", admin.accountId(), Instant.ofEpochMilli(1000), null, "Active", Set.of("first", "second")));

            clock.set(2000);
            keys.revoke(admin.accountId(), id);
            assertThatThrownBy(() -> keys.resolve("a".repeat(64))).isInstanceOf(JdbcBrowserSessionStore.Unauthorized.class);
            clock.set(3000);
            keys.revoke(admin.accountId(), id);
            assertThat(keys.list(admin.accountId())).singleElement().satisfies(key -> {
                assertThat(key.status()).isEqualTo("Revoked");
                assertThat(key.revokedAt()).isEqualTo(Instant.ofEpochMilli(2000));
            });
            assertThatThrownBy(() -> keys.revoke(admin.accountId(), "unknown")).isInstanceOf(NoSuchElementException.class);
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit WHERE action_name = 'AUTOSCALER_KEY_ISSUED'")).isOne();
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit WHERE action_name = 'AUTOSCALER_KEY_REVOKED'")).isOne();
        }
    }

    @Test
    void autoscalerKeySurvivesItsIssuer() throws Exception {
        try (var store = open()) {
            var accounts = store.accounts();
            var issuer = accounts.createFirstAdmin("issuer@example.org", "test-password", "", "").orElseThrow();
            var other = accounts.registerMember("other@example.org", "test-password", "", "").orElseThrow();
            accounts.updateAccess(issuer.accountId(), other.accountId(), JdbcAccountStore.Role.ADMIN, true);
            addPool(store, "pool");
            var keys = new JdbcAutoscalerKeyStore(store, () -> 1000);
            String id = keys.issue(issuer.accountId(), "Cluster", Set.of("pool"), "ctas_abcdefgh", "a".repeat(64));

            accounts.updateAccess(other.accountId(), issuer.accountId(), JdbcAccountStore.Role.ADMIN, false);

            assertThat(keys.resolve("a".repeat(64))).isEqualTo(new JdbcAutoscalerKeyStore.Identity(id, Set.of("pool")));
        }
    }

    @Test
    void deletingAPoolRemovesItFromAutoscalerKeys() throws Exception {
        try (var store = open()) {
            var admin = store.accounts().createFirstAdmin("admin@example.org", "test-password", "", "").orElseThrow();
            addPool(store, "first");
            addPool(store, "second");
            var keys = new JdbcAutoscalerKeyStore(store, () -> 1000);
            String id = keys.issue(admin.accountId(), "Cluster", Set.of("first", "second"), "ctas_abcdefgh", "a".repeat(64));

            assertThat(store.deleteAgentPool("first")).isTrue();

            assertThat(keys.resolve("a".repeat(64))).isEqualTo(new JdbcAutoscalerKeyStore.Identity(id, Set.of("second")));
        }
    }

    @Test
    void autoscalerKeyNeedsAnAdministratorAndIndependentPools() throws Exception {
        try (var store = open()) {
            var admin = store.accounts().createFirstAdmin("admin@example.org", "test-password", "", "").orElseThrow();
            var member = store.accounts().registerMember("member@example.org", "test-password", "", "").orElseThrow();
            addPool(store, "independent");
            addPool(store, "managed");
            execute("UPDATE dist_agent_pools SET provisioning_revision = 1 WHERE pool_id = 'managed'");
            var keys = new JdbcAutoscalerKeyStore(store, () -> 1000);
            var pools = Set.of("independent");

            assertThatThrownBy(() -> keys.issue(member.accountId(), "Cluster", pools, "ctas_abcdefgh", "a".repeat(64)))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> keys.list(member.accountId())).isInstanceOf(SecurityException.class);
            assertThatThrownBy(() -> keys.revoke(member.accountId(), "any")).isInstanceOf(SecurityException.class);
            for (Set<String> refused : List.of(Set.<String>of(), Set.of("managed"))) {
                assertInvalidField("poolIds", () -> keys.issue(admin.accountId(), "Cluster", refused, "ctas_abcdefgh", "a".repeat(64)));
            }
            for (String name : Arrays.asList(null, " ", "n".repeat(256))) {
                assertInvalidField("name", () -> keys.issue(admin.accountId(), name, pools, "ctas_abcdefgh", "a".repeat(64)));
            }
            var oneUnknown = new LinkedHashSet<>(List.of("independent", "unknown"));
            assertThatThrownBy(() -> keys.issue(admin.accountId(), "Cluster", oneUnknown, "ctas_abcdefgh", "a".repeat(64)))
                    .isInstanceOf(NoSuchElementException.class);
            for (String table : List.of("dist_autoscaler_keys", "dist_autoscaler_key_pools")) {
                assertThat(count("SELECT COUNT(*) FROM " + table)).as(table).isZero();
            }
            assertThat(count("SELECT COUNT(*) FROM dist_auth_audit WHERE action_name = 'AUTOSCALER_KEY_ISSUED'")).isZero();
        }
    }

    private static void addPool(JdbcDistributionStore store, String id) {
        store.insertAgentPool(new AgentPoolRecord(id, id, Map.of(), 1, 1, 1), null, null);
    }

    private static void assertInvalidField(String field, ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(InvalidAccountField.class,
                invalid -> assertThat(invalid.field()).isEqualTo(field));
    }

    private int count(String query) throws SQLException {
        try (var conn = DriverManager.getConnection(url(), username(), password());
             var stmt = conn.createStatement(); var rows = stmt.executeQuery(query)) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (var conn = DriverManager.getConnection(url(), username(), password()); var stmt = conn.createStatement()) {
            stmt.execute(sql);
        }
    }
}
