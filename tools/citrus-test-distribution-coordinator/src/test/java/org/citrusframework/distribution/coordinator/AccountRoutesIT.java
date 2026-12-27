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

package org.citrusframework.distribution.coordinator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import java.util.concurrent.TimeUnit;

import io.vertx.core.Vertx;
import io.vertx.ext.web.Router;
import org.citrusframework.distribution.auth.AccountService;
import org.citrusframework.distribution.auth.ApiCredentialService;
import org.citrusframework.distribution.config.DistributionJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AccountRoutesIT extends AccountHttpFixture {
    @Test
    void acceptsSixSimultaneousTokenExchangesAndReleasesCapacity() throws Exception {
        int limit = 6;
        var entered = new CountDownLatch(limit);
        var release = new CountDownLatch(1);
        var credentials = mock(ApiCredentialService.class);
        when(credentials.exchange(null, "client_credentials")).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Exchange timed out");
            return Map.of("access_token", "fixture");
        });

        var vertx = Vertx.vertx();
        try {
            var router = Router.router(vertx);
            new AccountRoutes(null, mock(BrowserSessionRoutes.class), credentials, null, null, null, null, limit).mount(router);
            var server = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.actualPort() + "/token"))
                    .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials")).build();
            var pending = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            for (int i = 0; i < limit; i++) {
                pending.add(client.sendAsync(request, HttpResponse.BodyHandlers.ofString()));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var busy = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(busy.statusCode()).isEqualTo(503);
            assertThat(busy.headers().firstValue("Retry-After")).contains("1");
            release.countDown();
            for (var response : pending) assertThat(response.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        } finally {
            release.countDown();
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void registrationCapacityIsReleasedEvenWhenAnAccountCannotBeCreated() throws Exception {
        var accounts = mock(AccountService.class);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        when(accounts.registerMember("a@example.org", "test", null, null)).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Registration timed out");
            return Optional.empty();
        });
        var vertx = Vertx.vertx();
        try {
            var router = Router.router(vertx);
            new AccountRoutes(accounts, mock(BrowserSessionRoutes.class), null, null, null, null, null, 4).mount(router);
            var server = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.actualPort() + "/api/register"))
                    .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"email":"a@example.org","password":"test"}
                            """)).build();
            var pending = List.of(client.sendAsync(request, HttpResponse.BodyHandlers.ofString()),
                    client.sendAsync(request, HttpResponse.BodyHandlers.ofString()));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var busy = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(busy.statusCode()).isEqualTo(503);
            assertThat(busy.headers().firstValue("Retry-After")).contains("1");
            release.countDown();
            for (var response : pending) assertThat(response.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(403);
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
        } finally {
            release.countDown();
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectsWeakNewPasswordsAtSetupAndAllowsRetry() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var expanded = DistributionJson.mapper().writeValueAsString(java.util.Map.of(
                    "email", "İ".repeat(159) + "@a.b", "password", "Valid-Password123"));
            var invalidEmail = client.send(registration(server, expanded), HttpResponse.BodyHandlers.ofString());
            assertThat(invalidEmail.statusCode()).isEqualTo(400);
            assertThat(invalidEmail.body()).contains("email");
            for (String invalid : List.of("Abcdefghijk12!", "all-lowercase-123", "ALL-UPPERCASE-123",
                    "No-digits-in-this", "MissingSymbol123", "Whitespace Only123", "Ab1!" + "🍋".repeat(10),
                    "Ab1!" + "🍋".repeat(18))) {
                var body = DistributionJson.mapper().writeValueAsString(java.util.Map.of("email", "a@example.org", "password", invalid));
                var response = client.send(registration(server, body), HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).isEqualTo(400);
                assertThat(response.body()).containsIgnoringCase("character").doesNotContain(invalid);
            }
            assertStatus(server, false);
            var valid = registration(server, "{\"email\":\"a@example.org\",\"password\":\"Orange-Lemon123\"}");
            assertThat(client.send(valid, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        }
    }

    @Test
    @org.junit.jupiter.api.parallel.ResourceLock(org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES)
    void retentionUsesNinetyDaysByDefaultAndHonorsTheConfiguredCutoff() throws Exception {
        String property = "citrus.test.distribution.auditRetentionDays";
        String previous = System.getProperty(property);
        var config = config();
        long day = Duration.ofDays(1).toMillis();
        try (var store = new org.citrusframework.distribution.store.JdbcDistributionStore(config.jdbcUrl(),
                config.jdbcUsername(), config.jdbcPassword(), config.jdbcPool(), () -> day)) {
            store.initialize();
            store.accounts().createFirstAdmin("audit@example.org", "local-password", "", "").orElseThrow();
            System.clearProperty(property);
            DistributionCoordinatorServer.authenticationCleanup(store.accounts(), () -> 91 * day,
                    DistributionCoordinatorServer.auditRetentionMillis()).run();
            try (var connection = DriverManager.getConnection(config.jdbcUrl(),config.jdbcUsername(),config.jdbcPassword());
                 var query = connection.prepareStatement("SELECT COUNT(*) FROM dist_auth_audit")) {
                try (var rows = query.executeQuery()) { rows.next(); assertThat(rows.getInt(1)).isEqualTo(2); }
                System.setProperty(property, "89");
                DistributionCoordinatorServer.authenticationCleanup(store.accounts(), () -> 91 * day,
                    DistributionCoordinatorServer.auditRetentionMillis()).run();
                try (var rows = query.executeQuery()) { rows.next(); assertThat(rows.getInt(1)).isZero(); }
            }
        } finally {
            if (previous == null) System.clearProperty(property); else System.setProperty(property, previous);
        }
    }

    @Test
    void unsuccessfulSignInsShareOneDiagnosticPerMinute() {
        var diagnostics = new SignInDiagnostics();
        assertThat(diagnostics.shouldReport(0)).isTrue();
        assertThat(diagnostics.shouldReport(1)).isFalse();
        assertThat(diagnostics.shouldReport(59_999)).isFalse();
        assertThat(diagnostics.shouldReport(60_000)).isTrue();
    }

    @Test
    void onePublicRegistrationSucceedsAndSetupStaysClosedAfterRestart() throws Exception {
        var config = config();
        String body = """
                {"email":"Admin@example.org","password":"First-Admin-1234","firstName":"First","lastName":"Admin"}
                """;
        try (var server = new DistributionCoordinatorServer(config)) {
            server.start();
            assertStatus(server, false);
            try (var conn = DriverManager.getConnection(config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword());
                 var stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE dist_auth_settings SET registration_enabled = FALSE");
            }
            baseUrl = server.baseUrl();
            assertPublicRegistration(false);
            assertThat(registerMember(body).statusCode()).isEqualTo(403);
            var left = client.sendAsync(registration(server, body), HttpResponse.BodyHandlers.ofString());
            var right = client.sendAsync(registration(server, body.replace("Admin@", "Other@")), HttpResponse.BodyHandlers.ofString());
            var responses = List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS));
            assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200, 409);
            var winner = responses.stream().filter(r -> r.statusCode() == 200).findFirst().orElseThrow();
            assertThat(winner.headers().firstValue("Cache-Control")).contains("no-store");
            var result = DistributionJson.mapper().readTree(winner.body());
            assertThat(result.propertyNames()).containsExactlyInAnyOrder("clientId", "clientSecret");
            assertThat(result.get("clientId").asString()).isNotBlank();
            assertThat(result.get("clientSecret").asString()).isNotBlank();
            assertStatus(server, true);
        }
        try (var restarted = new DistributionCoordinatorServer(config)) {
            restarted.start();
            assertStatus(restarted, true);
            var response = client.send(registration(restarted, body), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(409);
            assertThat(response.body()).doesNotContain("password", "clientSecret");
        }
    }

    @Test
    void auditFailureIsRetryableAndDoesNotConsumeSetup() throws Exception {
        var config = config();
        try (var server = new DistributionCoordinatorServer(config)) {
            server.start();
            var request = registration(server, """
                    {"email":"first@example.org","password":"Team-Fixture1234"}
                    """);
            try (var conn = DriverManager.getConnection(config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword());
                 var stmt = conn.createStatement()) {
                stmt.execute("ALTER TABLE dist_auth_audit ADD CONSTRAINT reject_setup_audit CHECK (action_name <> 'CREDENTIAL_CREATED')");
                var failed = client.send(request, HttpResponse.BodyHandlers.ofString());
                assertThat(failed.statusCode()).isEqualTo(503);
                assertThat(failed.headers().firstValue("Retry-After")).isPresent();
                assertThat(failed.body()).doesNotContain("clientSecret", "Team-Fixture1234", "SQLException");
                assertStatus(server, false);
                stmt.execute("ALTER TABLE dist_auth_audit DROP CONSTRAINT reject_setup_audit");
            }
            assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            assertStatus(server, true);
        }
    }


    @Test
    void cookiesDropSecureOnlyWhenPlainHttpIsExplicitlyAllowed() throws Exception {
        var config = DistributionCoordinatorConfig.builder().port(0).cacheDir(directory.resolve("cache"))
                .jdbcUrl("jdbc:hsqldb:file:" + directory.resolve("db") + ";shutdown=true").allowInsecureHttp(true).build();
        try (var server = new DistributionCoordinatorServer(config)) {
            server.start();
            baseUrl = server.baseUrl();
            assertThat(client.send(registration(server, """
                    {"email":"admin@example.org","password":"Team-Fixture1234"}
                    """), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            var plain = login("Team-Fixture1234", true);
            assertThat(plain.statusCode()).isEqualTo(200);
            assertThat(plain.headers().allValues("Set-Cookie")).hasSize(2).allSatisfy(v ->
                    assertThat(v.toLowerCase()).contains("httponly", "samesite=").doesNotContain("secure"));
            var proxied = browser("POST", "/api/authenticate", "", "username=ADMIN%40example.org&password=Team-Fixture1234",
                    "Content-Type", "application/x-www-form-urlencoded", "X-Forwarded-Proto", "https");
            assertThat(proxied.statusCode()).isEqualTo(200);
            assertThat(proxied.headers().allValues("Set-Cookie")).isNotEmpty().allSatisfy(v ->
                    assertThat(v.toLowerCase()).contains("secure"));
        }
    }

    @Test
    void onlyExplicitActivityExtendsIdleTimeAndRememberedSessionsRequireOneTimeResume() throws Exception {
        var now = new AtomicLong(System.currentTimeMillis());
        try (var server = new DistributionCoordinatorServer(config(), UnaryOperator.identity(), 8192, now::get)) {
            server.start();
            baseUrl = server.baseUrl();
            assertThat(client.send(registration(server, """
                    {"email":"admin@example.org","password":"Team-Fixture1234"}
                    """), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            assertThat(login("wrong", false).statusCode()).isEqualTo(401);
            var signedIn = login("Team-Fixture1234", true);
            assertThat(signedIn.statusCode()).isEqualTo(200);
            assertThat(signedIn.headers().allValues("Set-Cookie")).allSatisfy(v ->
                    assertThat(v.toLowerCase()).contains("httponly", "secure", "samesite="));
            String remember = cookie(signedIn, "CTD_REMEMBER");
            String session = cookie(signedIn, "CTD_SESSION");
            var account = browser("GET", "/api/account", session, "");
            assertThat(field(account, "email")).isEqualTo("admin@example.org");
            assertThat(DistributionJson.mapper().readTree(account.body()).get("canChangePassword").asBoolean()).isTrue();
            String csrf = field(account, "csrfToken");
            now.addAndGet(Duration.ofMinutes(29).toMillis());
            assertThat(browser("POST", "/api/session/activity", session, "").statusCode()).isEqualTo(403);
            assertThat(browser("POST", "/api/session/activity", session, "", "X-CSRF-Token", csrf).statusCode()).isEqualTo(204);
            now.addAndGet(Duration.ofMinutes(30).toMillis() - 1);
            assertThat(browser("GET", "/api/account", session, "").statusCode()).isEqualTo(200);
            now.incrementAndGet();
            assertThat(browser("GET", "/api/account", session, "").statusCode()).isEqualTo(401);
            var passive = browser("GET", "/api/session/resume", remember, "");
            assertThat(passive.headers().firstValue("Cache-Control")).contains("no-store");
            String token = field(passive, "resumeToken");
            assertThat(passive.headers().allValues("Set-Cookie")).isEmpty();
            assertThat(browser("GET", "/api/account", remember, "").statusCode()).isEqualTo(401);
            assertThat(browser("POST", "/api/session/resume", remember, "", "Origin", "https://other.example",
                    "X-Resume-Token", token).statusCode()).isEqualTo(403);
            var request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/session/resume"))
                    .POST(HttpRequest.BodyPublishers.noBody()).header("Cookie", remember)
                    .header("Origin", baseUrl).header("X-Resume-Token", token).build();
            var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            var replies = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(replies).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(204, 403);
            var resumed = replies.stream().filter(r -> r.statusCode() == 204).findFirst().orElseThrow();
            assertThat(resumed.headers().firstValue("Cache-Control")).contains("no-store");
            assertThat(browser("POST", "/api/session/resume", remember, "", "Origin", baseUrl, "X-Resume-Token", token)
                    .statusCode()).isEqualTo(403);
            String fresh = cookie(resumed, "CTD_SESSION");
            assertThat(browser("GET", "/api/account", fresh, "").statusCode()).isEqualTo(200);
            assertThat(fresh).isNotEqualTo(session);
            assertThat(browser("POST", "/api/logout", fresh, "", "X-CSRF-Token", csrf).statusCode()).isEqualTo(403);
            now.addAndGet(Duration.ofMinutes(31).toMillis());
            String pending = field(browser("GET", "/api/session/resume", remember, ""), "resumeToken");
            assertThat(browser("POST", "/api/logout", remember, "", "Origin", "https://other.example", "X-Resume-Token", pending)
                    .statusCode()).isEqualTo(403);
            var logout = browser("POST", "/api/logout", remember, "", "Origin", baseUrl, "X-Resume-Token", pending);
            assertThat(logout.statusCode()).isEqualTo(200);
            assertThat(logout.headers().allValues("Set-Cookie")).hasSize(2).allSatisfy(v -> assertThat(v).contains("Max-Age=0"));
            assertThat(browser("POST", "/api/session/resume", remember, "", "Origin", baseUrl, "X-Resume-Token", pending)
                    .statusCode()).isEqualTo(401);
            assertThat(browser("GET", "/api/account", fresh, "").statusCode()).isEqualTo(401);
            assertThat(browser("GET", "/api/session/resume", remember, "").body()).isEqualTo("{\"available\":false}");

            var ordinary = login("Team-Fixture1234", false);
            assertThat(ordinary.headers().allValues("Set-Cookie")).noneMatch(v -> v.startsWith("CTD_REMEMBER=") && !v.contains("Max-Age=0"));
            var rememberedAgain = login("Team-Fixture1234", true);
            now.addAndGet(Duration.ofDays(30).toMillis());
            assertThat(browser("GET", "/api/session/resume", cookie(rememberedAgain, "CTD_REMEMBER"), "").body())
                    .isEqualTo("{\"available\":false}");
        }
    }

    @Test
    void publicMemberRegistrationAndAdminToggleApplyToAlreadyOpenForms() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            baseUrl = server.baseUrl();
            String member = """
                    {"email":"member@example.org","password":"Team-Fixture1234","authorities":["ROLE_ADMIN"]}
                    """;
            assertPublicRegistration(true);
            assertThat(registerMember(member).statusCode()).isEqualTo(403);
            assertThat(client.send(registration(server, """
                    {"email":"admin@example.org","password":"Team-Fixture1234"}
                    """), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            var created = registerMember(member);
            assertThat(created.statusCode()).isEqualTo(200);
            assertThat(created.headers().firstValue("Cache-Control")).contains("no-store");
            var credentials = DistributionJson.mapper().readTree(created.body());
            assertThat(credentials.propertyNames()).containsExactlyInAnyOrder("clientId", "clientSecret");
            assertThat(credentials.get("clientSecret").asString()).isNotBlank();
            assertThat(registerMember(member.replace("member@", "MEMBER@")).statusCode()).isEqualTo(409);
            String adminCookie = cookie(login("Team-Fixture1234", false), "CTD_SESSION");
            String adminCsrf = field(browser("GET", "/api/account", adminCookie, ""), "csrfToken");
            var signedIn = browser("POST", "/api/authenticate", "", "username=member%40example.org&password=Team-Fixture1234",
                    "Content-Type", "application/x-www-form-urlencoded");
            String memberCookie = cookie(signedIn, "CTD_SESSION");
            var account = browser("GET", "/api/account", memberCookie, "");
            assertThat(DistributionJson.mapper().readTree(account.body()).get("authorities").toString()).isEqualTo("[\"ROLE_MEMBER\"]");
            var listed = browser("GET", "/api/account/api-credentials", memberCookie, "");
            var entries = DistributionJson.mapper().readTree(listed.body());
            assertThat(entries.size()).isOne();
            var entry = entries.get(0);
            assertThat(entry.get("clientId").asString()).isEqualTo(credentials.get("clientId").asString());
            assertThat(entry.get("active").asBoolean()).isTrue();
            assertThat(entry.get("name").asString()).isEqualTo("Default API Credential");
            assertThat(entry.get("scopeMode").asString()).isEqualTo("INHERIT_USER");
            assertThat(entry.get("expiresAt").isNull()).isTrue();
            assertThat(listed.body()).doesNotContain(credentials.get("clientSecret").asString());
            assertThat(toggle("", "", "{}").statusCode()).isEqualTo(401);
            assertThat(toggle(memberCookie, field(account, "csrfToken"), "{}").statusCode()).isEqualTo(403);
            assertThat(toggle(adminCookie, "invalid", "{}").statusCode()).isEqualTo(403);
            for (String invalid : List.of("{}", "{\"enabled\":null}", "{\"enabled\":\"false\"}")) {
                assertThat(toggle(adminCookie, adminCsrf, invalid).statusCode()).isEqualTo(400);
            }
            assertPublicRegistration(true);
            String submittedLater = member.replace("member@", "later@");
            var closed = toggle(adminCookie, adminCsrf, "{\"enabled\":false}");
            assertThat(closed.statusCode()).isEqualTo(200);
            assertThat(closed.body()).isEqualTo("{\"enabled\":false}");
            assertPublicRegistration(false);
            assertThat(registerMember(submittedLater).statusCode()).isEqualTo(403);
            assertThat(registerMember(member).statusCode()).isEqualTo(403);
            assertThat(toggle(adminCookie, adminCsrf, "{\"enabled\":true}").statusCode()).isEqualTo(200);
            assertPublicRegistration(true);
            assertThat(registerMember(submittedLater).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void selfServiceAndAdministratorManagementEnforcePasswordEligibility() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            baseUrl = server.baseUrl();
            client.send(registration(server, """
                    {"email":"admin@example.org","password":"Team-Fixture1234"}
                    """), HttpResponse.BodyHandlers.ofString());
            registerMember("{\"email\":\"member@example.org\",\"password\":\"Team-Fixture1234\"}");
            String session = cookie(login("Team-Fixture1234", false), "CTD_SESSION");
            String csrf = field(browser("GET", "/api/account", session, ""), "csrfToken");
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", csrf};
            assertThat(browser("POST", "/api/account", session, "{\"firstName\":\"Local\",\"lastName\":\"Admin\"}", headers).statusCode()).isEqualTo(200);
            assertThat(field(browser("GET", "/api/account", session, ""), "firstName")).isEqualTo("Local");
            String change = "{\"currentPassword\":\"Team-Fixture1234\",\"newPassword\":\"Changed-Admin-1234\"}";
            assertThat(browser("POST", "/api/account/change-password", session, change.replace("Team-Fixture1234","wrong"), headers).statusCode()).isEqualTo(400);
            assertThat(browser("POST", "/api/account/change-password", session, change, headers).statusCode()).isEqualTo(200);
            assertThat(login("Team-Fixture1234", false).statusCode()).isEqualTo(401);
            assertThat(login("Changed-Admin-1234", false).statusCode()).isEqualTo(200);
            var config = config();
            try (var conn = DriverManager.getConnection(config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword());
                 var stmt = conn.createStatement()) {
                stmt.execute("INSERT INTO dist_accounts (account_id,email,first_name,last_name,active,deleted) "
                        + "VALUES ('github','github@example.org','Original','',TRUE,FALSE)");
                stmt.execute("INSERT INTO dist_account_roles VALUES ('github','MEMBER')");
            }
            var users = browser("GET", "/api/users", session, "");
            assertThat(users.statusCode()).isEqualTo(200);
            String memberId = null;
            for (var user : DistributionJson.mapper().readTree(users.body())) {
                boolean github = user.get("id").asString().equals("github");
                assertThat(user.get("canResetPassword").asBoolean()).isEqualTo(!github);
                if (user.get("email").asString().equals("member@example.org")) {
                    memberId = user.get("id").asString();
                }
            }
            String edit = "{\"firstName\":\"Updated\",\"authorities\":[\"ROLE_MAINTAINER\"],\"password\":\"Changed-Member-1234\"}";
            var rejected = browser("PUT", "/api/users/github", session, edit, headers);
            assertThat(rejected.statusCode()).isEqualTo(409);
            var weakReset = edit.replace("Changed-Member-1234", "short");
            assertThat(browser("PUT", "/api/users/github", session, weakReset, headers).statusCode()).isEqualTo(409);
            assertThat(rejected.body()).contains("This account signs in with GitHub and has no local password to reset.");
            assertThat(browser("GET", "/api/users", session, "").body()).contains("Original").doesNotContain("Updated");
            String member = "/api/users/" + memberId;
            assertThat(browser("PUT", member, session, edit, headers).statusCode()).isEqualTo(200);
            var signedIn = browser("POST", "/api/authenticate", "", "username=member%40example.org&password=Changed-Member-1234",
                    "Content-Type", "application/x-www-form-urlencoded");
            assertThat(browser("GET", "/api/users", cookie(signedIn, "CTD_SESSION"), "").statusCode()).isEqualTo(403);
            assertThat(browser("DELETE", member, session, "", headers).statusCode()).isEqualTo(200);
            assertThat(browser("GET", "/api/users", session, "").body()).doesNotContain("member@example.org");
            assertThat(registerMember("{\"email\":\"MEMBER@example.org\",\"password\":\"Changed-Member-1234\"}").statusCode()).isEqualTo(409);
            assertThat(browser("PUT", member, session, edit, headers).statusCode()).isEqualTo(404);
        }
    }




    @Test
    void rejectsInvalidRequestsWithoutClosingSetup() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            for (String invalid : List.of("{", "null", "[]", "{}", "{\"email\":\"invalid\",\"password\":\"sensitive\"}",
                    "{\"email\":\"a@b.co\",\"password\":1234}", "{\"email\":\"a@b.co\",\"password\":\"x\"}")) {
                var response = client.send(registration(server, invalid), HttpResponse.BodyHandlers.ofString());
                assertThat(response.statusCode()).as(invalid).isEqualTo(400);
                assertThat(response.body()).doesNotContain("sensitive");
            }
            assertStatus(server, false);
        }
    }
}
