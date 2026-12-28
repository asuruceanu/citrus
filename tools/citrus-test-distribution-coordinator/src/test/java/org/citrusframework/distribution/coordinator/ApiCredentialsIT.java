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
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.config.DistributionJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class ApiCredentialsIT extends AccountHttpFixture {
    @Test
    void bothLocalRegistrationFlowsIssueExactlyOneOwnedRevocableMachineCredential() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            baseUrl = server.baseUrl();
            for (String role : List.of("admin", "member")) {
                String body = "{\"email\":\"" + role + "@example.org\",\"password\":\"Team-Fixture1234\"}";
                String registration = role.equals("admin") ? "/api/setup/admin" : "/api/register";
                var issued = browser("POST", registration, "", body, "Content-Type", "application/json");
                String id = field(issued, "clientId");
                String secret = field(issued, "clientSecret");
                assertThat(browser("POST", registration, "", body, "Content-Type", "application/json").statusCode()).isEqualTo(409);
                var login = browser("POST", "/api/authenticate", "", "username=" + role + "%40example.org&password=Team-Fixture1234",
                        "Content-Type", "application/x-www-form-urlencoded");
                String session = cookie(login, "CTD_SESSION");
                String csrf = field(browser("GET", "/api/account", session, ""), "csrfToken");
                String path = "/api/account/api-credentials";
                var list = browser("GET", path, session, "");
                var rows = DistributionJson.mapper().readTree(list.body());
                assertThat(rows.size()).isOne();
                var entry = rows.get(0);
                assertThat(entry.get("clientId").asString()).isEqualTo(id);
                assertThat(entry.get("name").asString()).isEqualTo("Default API Credential");
                assertThat(entry.get("active").asBoolean()).isTrue();
                assertThat(entry.get("scopeMode").asString()).isEqualTo("INHERIT_USER");
                assertThat(entry.get("expiresAt").isNull()).isTrue();
                assertThat(list.body()).doesNotContain(secret, "secretHash");
                String bearer = "Bearer " + field(exchange(id, secret), "access_token");
                String run = "/api/v1/sessions/" + createRun(bearer);
                assertThat(browser("GET", run, "", "", "Authorization", bearer).statusCode()).isEqualTo(200);
                assertThat(browser("DELETE", path + "/" + id, session, "", "X-CSRF-Token", csrf).statusCode()).isEqualTo(200);
                assertThat(exchange(id, secret).statusCode()).isEqualTo(401);
                assertThat(browser("GET", run, "", "", "Authorization", bearer).statusCode()).isEqualTo(401);
            }
        }
    }

    @Test
    void provisionerChangesTheWorkerLimitsOfItsOwnPool() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            var credential = browser("POST", "/api/admin/provisioner-credentials", admin[0],
                    "{\"name\":\"Provisioner\",\"poolNames\":[\"Scaled\"]}",
                    "Content-Type", "application/json", "X-CSRF-Token", admin[1]);
            String bearer = "Bearer " + field(exchange(field(credential, "clientId"), field(credential, "clientSecret")),
                    "access_token");
            String[] headers = {"Content-Type", "application/json", "Authorization", bearer};
            var created = browser("POST", "/api/v1/agent-pools", "",
                    "{\"displayName\":\"Scaled\",\"minWorkers\":1,\"maxWorkers\":20}", headers);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            String pool = DistributionJson.mapper().readTree(created.body()).get("pool").get("poolId").asString();

            var changed = browser("PUT", "/api/v1/agent-pools/" + pool, "",
                    "{\"displayName\":\"Scaled\",\"maxWorkers\":5}", headers);

            assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
            var row = DistributionJson.mapper().readTree(changed.body());
            assertThat(row.get("minWorkers").asInt()).isEqualTo(1);
            assertThat(row.get("maxWorkers").asInt()).isEqualTo(5);
        }
    }

    @Test
    void credentialsExchangeRotateAndExpireOnTheirOriginalDeadline() throws Exception {
        var now = new AtomicLong(System.currentTimeMillis());
        try (var server = new DistributionCoordinatorServer(config(), UnaryOperator.identity(), 8192, now::get)) {
            server.start();
            var admin = adminHeaders(server);
            String path = "/api/account/api-credentials";
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            var list = browser("GET", path, admin[0], "");
            assertThat(list.statusCode()).isEqualTo(200);
            var initial = DistributionJson.mapper().readTree(list.body()).get(0);
            assertThat(initial.get("name").asString()).isEqualTo("Default API Credential");
            assertThat(initial.get("scopeMode").asString()).isEqualTo("INHERIT_USER");
            assertThat(initial.get("expiresAt").isNull()).isTrue();
            assertThat(list.body()).doesNotContain("clientSecret", "secretHash");
            assertThat(browser("POST", path, admin[0], "{\"name\":\"CI\"}", headers).statusCode()).isEqualTo(400);
            String expiry = java.time.Instant.ofEpochMilli(now.get() + 300000).toString();
            String body = "{\"name\":\"CI\",\"permissions\":[\"runs.read\"],\"expiresAt\":\"" + expiry + "\"}";
            var invalidExpiry = browser("POST", path, admin[0], body.replace(expiry, "2000-01-01T12:00:00Z"), headers);
            assertThat(invalidExpiry.statusCode()).isEqualTo(400);
            assertThat(invalidExpiry.body()).contains("expiresAt");
            var created = browser("POST", path, admin[0], body, headers);
            String id = field(created, "clientId");
            String secret = field(created, "clientSecret");
            var issued = exchange(id, secret);
            assertThat(issued.statusCode()).isEqualTo(200);
            var token = DistributionJson.mapper().readTree(issued.body());
            assertThat(token.propertyNames()).containsExactlyInAnyOrder("access_token","token_type","expires_in","scopes");
            assertThat(token.get("access_token").isString()).isTrue();
            assertThat(token.get("token_type").asString()).isEqualTo("bearer");
            assertThat(token.get("expires_in").isIntegralNumber()).isTrue();
            assertThat(token.get("expires_in").asInt()).isEqualTo(300);
            assertThat(token.get("scopes").asString()).isEqualTo("read write trust");
            var rotated = browser("POST", path + "/" + id + "/rotate", admin[0], "", headers);
            assertThat(field(rotated, "clientId")).isEqualTo(id);
            String fresh = field(rotated, "clientSecret");
            assertThat(exchange(id, secret).statusCode()).isEqualTo(401);
            assertThat(exchange(id, fresh).statusCode()).isEqualTo(200);
            now.addAndGet(300000);
            assertThat(exchange(id, fresh).statusCode()).isEqualTo(401);
            assertThat(browser("DELETE", path + "/" + id, admin[0], "", headers).statusCode()).isEqualTo(200);
            assertThat(browser("GET", path, admin[0], "").body()).doesNotContain(id);
        }
    }

    @Test
    void CIStagingAndRunReadsAreBoundToTheIssuingCredential() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] ui = {"Content-Type","application/json","X-CSRF-Token",admin[1]};
            String credentials = "/api/account/api-credentials";
            var first = browser("POST",credentials,admin[0],"{\"name\":\"First\",\"scopeMode\":\"INHERIT_USER\"}",ui);
            String clientId = field(first,"clientId");
            String a = "Bearer " + field(exchange(clientId,field(first,"clientSecret")),"access_token");
            String b = machine(admin[0], ui);
            String run = createRun(a);
            String other = createRun(b);
            String root = "/api/v1/sessions/";
            String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest("data".getBytes()));
            String declared = "{\"digests\":[\"" + digest + "\"]}";
            assertThat(browser("GET",root+run,"","","Authorization",b).statusCode()).isEqualTo(403);
            assertThat(browser("POST",root+run+"/cache/missing","",declared,"Authorization",b,"Content-Type","application/json").statusCode()).isEqualTo(403);
            assertThat(browser("POST",root+run+"/cache/missing","",declared,"Authorization",a,"Content-Type","application/json").body()).contains(digest);
            var rotation = browser("POST",credentials+"/"+clientId+"/rotate",admin[0],"",ui);
            a = "Bearer " + field(exchange(clientId, field(rotation,"clientSecret")),"access_token");
            assertThat(browser("PUT",root+run+"/cache/blobs/"+digest,"","bad","Authorization",a).statusCode()).isEqualTo(400);
            assertThat(browser("PUT",root+run+"/cache/blobs/"+digest,"","data","Authorization",b).statusCode()).isEqualTo(403);
            assertThat(browser("PUT",root+run+"/cache/blobs/"+digest,"","data","Authorization",a).statusCode()).isEqualTo(201);
            assertThat(browser("POST",root+other+"/cache/missing","",declared,"Authorization",b,"Content-Type","application/json").body()).contains(digest);
            assertThat(browser("GET",root+run+"/output-blobs/"+digest,"","","Authorization",a).statusCode()).isEqualTo(403);
            String later = createRun(a);
            assertThat(browser("POST",root+later+"/cache/missing","",declared,"Authorization",a,"Content-Type","application/json").body()).isEqualTo("{\"missing\":[]}");
            String manifest = """
                    {"submissionId":"staged","moduleName":"fixture","classpathArtifacts":[
                    {"name":"input.txt","sha256":"%s","sizeBytes":4,"kind":"REGULAR_FILE"}],
                    "workUnits":[{"key":"probe","className":"Probe","estimatedDurationMs":1}],
                    "runner":{"contract":1,"artifacts":[{"name":"runner.jar","sha256":"%s","sizeBytes":4,"kind":"JAR"}]}}
                    """.formatted(digest, digest);
            var receipt = browser("POST", root+later+"/work", "", manifest, "Authorization", a, "Content-Type", "application/json",
                    ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT));
            assertThat(receipt.statusCode()).isEqualTo(200);
            assertThat(browser("PUT",root+other+"/cache/blobs/"+digest,"","data","Authorization",b).statusCode()).isBetween(200,201);
            assertThat(browser("POST","/api/v1/cache/missing","",declared,"Authorization",a,"Content-Type","application/json").statusCode()).isEqualTo(403);
            java.nio.file.Files.delete(directory.resolve("cache/blobs").resolve(digest.substring(0,2)).resolve(digest));
            assertThat(browser("POST",root+later+"/cache/missing","",declared,"Authorization",a,"Content-Type","application/json").body()).contains(digest);
            assertThat(browser("POST", root+later+"/abort", "", "{}", "Authorization", a, "Content-Type", "application/json").statusCode()).isEqualTo(200);
            var replay = browser("POST", root+later+"/work", "", manifest, "Authorization", a, "Content-Type", "application/json",
                    ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT));
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(replay.body()).isEqualTo(receipt.body());
            assertThat(browser("POST", root+later+"/work", "", manifest.replace("staged", "new"), "Authorization", a,
                    "Content-Type", "application/json", ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT)).statusCode()).isEqualTo(409);
            assertThat(browser("GET","/api/v1/workers","","","Authorization","Bearer distribution-token").statusCode()).isEqualTo(401);
            assertThat(browser("GET","/api/v1/workers","","").statusCode()).isEqualTo(401);
            assertThat(browser("GET","/api/v1/workers",admin[0],"").statusCode()).isEqualTo(200);
        }
    }

    @Test
    void revocationDuringStreamingUploadCannotGrantVerifiedInputOwnership() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type","application/json","X-CSRF-Token",admin[1]};
            String path = "/api/account/api-credentials";
            var pair = browser("POST", path, admin[0], "{\"name\":\"Uploader\",\"scopeMode\":\"INHERIT_USER\"}", headers);
            String id = field(pair, "clientId");
            String bearer = "Bearer " + field(exchange(id, field(pair, "clientSecret")), "access_token");
            String run = createRun(bearer);
            String cache = "/api/v1/sessions/" + run + "/cache";
            byte[] content = new byte[32_768];
            String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
            assertThat(browser("POST", cache+"/missing", "", "{\"digests\":[\"" + digest + "\"]}",
                    "Authorization",bearer,"Content-Type","application/json").statusCode()).isEqualTo(200);
            try (var in = new java.io.PipedInputStream(content.length); var out = new java.io.PipedOutputStream(in)) {
                var upload = HttpRequest.newBuilder(URI.create(baseUrl + cache + "/blobs/" + digest))
                        .header("Authorization",bearer).PUT(HttpRequest.BodyPublishers.ofInputStream(() -> in)).build();
                var result = client.sendAsync(upload, HttpResponse.BodyHandlers.discarding());
                out.write(content, 0, content.length / 2);
                out.flush();
                boolean receiving = false;
                long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!receiving && System.nanoTime() < timeout) {
                    var uploading = directory.resolve("cache/tmp");
                    if (java.nio.file.Files.isDirectory(uploading)) {
                        try (var files = java.nio.file.Files.list(uploading)) {
                            receiving = files.anyMatch(file -> file.getFileName().toString().startsWith(digest.substring(0, 8)));
                        }
                    }
                    if (!receiving) Thread.sleep(10);
                }
                assertThat(receiving).as("coordinator opened the authenticated upload").isTrue();
                assertThat(browser("DELETE", path+"/"+id, admin[0], "", headers).statusCode()).isEqualTo(200);
                out.write(content, content.length / 2, content.length / 2);
                out.close();
                assertThat(result.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(401);
            }
            var config = config();
            try (var conn = java.sql.DriverManager.getConnection(config.jdbcUrl(),config.jdbcUsername(),config.jdbcPassword());
                 var statement = conn.prepareStatement("SELECT COUNT(*) FROM dist_verified_inputs WHERE digest=?")) {
                statement.setString(1, digest);
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isZero();
                }
            }
        }
    }

    @Test
    void quietReplayAndDashboardStreamsEndWhenTheirCallerExpires() throws Exception {
        var now = new AtomicLong(System.currentTimeMillis());
        try (var server = new DistributionCoordinatorServer(config(), UnaryOperator.identity(), 8192, now::get)) {
            server.start();
            var admin = adminHeaders(server);
            String[] ui = {"Content-Type","application/json","X-CSRF-Token",admin[1]};
            String token = machine(admin[0], ui);
            String run = createRun(token);
            var dashboard = openStream("/api/v1/events/stream?mode=dashboard", "Cookie", admin[0]);
            var replay = openStream("/api/v1/sessions/"+run+"/events", "Authorization", token);
            now.addAndGet(Duration.ofMinutes(30).toMillis());
            server.processAuthenticationExpiry();
            assertThat(dashboard.get(3, TimeUnit.SECONDS)).doesNotContain("session.created");
            assertThat(replay.isDone()).isFalse();
            now.addAndGet(Duration.ofHours(4).toMillis());
            server.processAuthenticationExpiry();
            assertThat(replay.get(3, TimeUnit.SECONDS)).isNotNull();
            assertThat(browser("GET","/api/v1/sessions/"+run,"","","Authorization",token).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void rotatedParentExpiryEndsOnlyItsOwnStreams() throws Exception {
        var now = new AtomicLong(System.currentTimeMillis());
        try (var server = new DistributionCoordinatorServer(config(), UnaryOperator.identity(), 8192, now::get)) {
            server.start();
            var admin = adminHeaders(server);
            String[] headers = {"Content-Type", "application/json", "X-CSRF-Token", admin[1]};
            String path = "/api/account/api-credentials";
            long deadline = now.get() + 300_000;
            var pair = browser("POST", path, admin[0], """
                    {"name":"Timed","permissions":["runs.submit","runs.read"],"expiresAt":"%s"}
                    """.formatted(java.time.Instant.ofEpochMilli(deadline)), headers);
            String id = field(pair, "clientId");
            var issued = exchange(id, field(pair, "clientSecret"));
            assertThat(field(issued, "expires_in")).isEqualTo("300");
            String before = "Bearer " + field(issued, "access_token");
            String events = "/api/v1/sessions/" + createRun(before) + "/events";
            var first = openStream(events, "Authorization", before);
            var rotate = browser("POST", path + "/" + id + "/rotate", admin[0], "", headers);
            String secret = field(rotate, "clientSecret");
            String after = "Bearer " + field(exchange(id, secret), "access_token");
            var second = openStream(events, "Authorization", after);
            var peer = browser("POST", path, admin[0], "{\"name\":\"Independent\",\"scopeMode\":\"INHERIT_USER\"}", headers);
            String peerId = field(peer,"clientId");
            var unbounded = exchange(peerId,field(peer,"clientSecret"));
            assertThat(field(unbounded, "expires_in")).isEqualTo("14400");
            String independent = "Bearer " + field(unbounded,"access_token");
            String peerEvents = "/api/v1/sessions/" + createRun(independent) + "/events";
            var other = openStream(peerEvents, "Authorization", independent);
            registerMember("{\"email\":\"member@example.org\",\"password\":\"Team-Fixture1234\"}");
            var signedIn = browser("POST", "/api/authenticate", "", "username=member%40example.org&password=Team-Fixture1234",
                    "Content-Type", "application/x-www-form-urlencoded");
            String member = cookie(signedIn,"CTD_SESSION");
            var memberAccount = browser("GET", "/api/account", member, "");
            var memberEvents = openStream("/api/v1/events/stream", "Cookie", member);
            assertThat(browser("GET", events, "", "", "Authorization", independent, "Last-Event-ID", "1").statusCode()).isEqualTo(403);
            assertThat(browser("GET", "/api/v1/events/stream", "", "", "Authorization", after).statusCode()).isEqualTo(403);
            now.set(deadline - 1);
            server.processAuthenticationExpiry();
            assertThat(first.isDone() || second.isDone()).isFalse();
            now.incrementAndGet();
            server.processAuthenticationExpiry();
            first.get(3, TimeUnit.SECONDS);
            second.get(3, TimeUnit.SECONDS);
            assertThat(other.isDone()).isFalse();
            assertThat(browser("GET", events, "", "", "Authorization", after, "Last-Event-ID", "1").statusCode()).isEqualTo(401);
            assertThat(exchange(id, secret).statusCode()).isEqualTo(401);
            assertThat(browser("DELETE",path+"/"+peerId,admin[0],"",headers).statusCode()).isEqualTo(200);
            other.get(3, TimeUnit.SECONDS);
            assertThat(browser("GET",peerEvents,"","","Authorization",independent,"Last-Event-ID","1").statusCode()).isEqualTo(401);
            assertThat(memberEvents.isDone()).isFalse();
            createRun(machine(admin[0],headers));
            assertThat(browser("PUT", "/api/users/" + field(memberAccount,"id"), admin[0], "{\"activated\":false}", headers).statusCode()).isEqualTo(200);
            assertThat(memberEvents.get(3,TimeUnit.SECONDS)).contains("session.created");
            assertThat(browser("GET",peerEvents,member,"").statusCode()).isEqualTo(401);
        }
    }

    private java.util.concurrent.CompletableFuture<String> openStream(String path, String header, String value) throws Exception {
        var response = client.send(HttpRequest.newBuilder(URI.create(baseUrl+path)).header(header, value).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        var reader = new java.io.BufferedReader(new java.io.InputStreamReader(response.body(), java.nio.charset.StandardCharsets.UTF_8));
        if (path.startsWith("/api/v1/sessions/")) {
            var replayed = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                    reader.lines().anyMatch(line -> line.contains("session.created")));
            assertThat(replayed.get(3, TimeUnit.SECONDS)).isTrue();
        }
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try (reader) {
                return reader.lines().collect(java.util.stream.Collectors.joining("\n"));
            } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
    }

    private String machine(String session, String[] ui) throws Exception {
        var created = browser("POST","/api/account/api-credentials",session,"{\"name\":\"CI\",\"scopeMode\":\"INHERIT_USER\"}",ui);
        return "Bearer " + field(exchange(field(created,"clientId"),field(created,"clientSecret")),"access_token");
    }

    private String createRun(String bearer) throws Exception {
        var res = browser("POST","/api/v1/sessions","","{\"projectName\":\"example\"}","Authorization",bearer,"Content-Type","application/json",
                ProtocolVersion.PROTOCOL_HEADER,Integer.toString(ProtocolVersion.CURRENT));
        assertThat(res.statusCode()).isEqualTo(201);
        return DistributionJson.mapper().readTree(res.body()).get("sessionId").asString();
    }

    @Test
    void provisionerCreatesItsReservedPoolAndRevocationPreservesTheWorkerKey() throws Exception {
        try (var server = new DistributionCoordinatorServer(config())) {
            server.start();
            var admin = adminHeaders(server);
            String[] ui = {"Content-Type","application/json","X-CSRF-Token",admin[1]};
            String path = "/api/admin/provisioner-credentials";
            String pools = "/api/v1/agent-pools";
            String unrelated = DistributionJson.mapper().readTree(browser("POST",pools,admin[0],"{\"displayName\":\"Other\"}",ui)
                    .body()).get("pool").get("poolId").asString();
            var issued = browser("POST",path,admin[0],"{\"name\":\"Provisioner\",\"poolNames\":[\"Local Docker\"]}",ui);
            String id = field(issued,"clientId");
            String token = "Bearer " + field(exchange(id,field(issued,"clientSecret")),"access_token");
            String[] machine = {"Content-Type","application/json","Authorization",token};
            assertThat(browser("GET",pools,"","",machine).body()).isEqualTo("[]");
            String request = "{\"displayName\":\"Local Docker\",\"capabilities\":{},\"minWorkers\":0,\"maxWorkers\":3}";
            assertThat(browser("PUT", pools+"/"+unrelated, admin[0], request, ui).statusCode()).isEqualTo(409);
            var pool = browser("POST",pools,"",request,machine);
            assertThat(pool.statusCode()).isEqualTo(201);
            var createdPool = DistributionJson.mapper().readTree(pool.body()).get("pool");
            assertThat(createdPool.get("minWorkers").asInt()).isZero();
            assertThat(createdPool.get("maxWorkers").asInt()).isEqualTo(3);
            String bound = createdPool.get("poolId").asString();
            assertThat(browser("POST",pools,"",request,machine).body()).contains(bound);
            assertThat(browser("GET",pools,"","",machine).body()).contains(bound).doesNotContain(unrelated);
            assertThat(browser("GET",pools+"/"+unrelated,"","",machine).statusCode()).isEqualTo(403);
            var key = browser("POST",pools+"/"+bound+"/keys","","{}",machine);
            assertThat(key.statusCode()).isEqualTo(201);
            String keyId = DistributionJson.mapper().readTree(key.body()).get("metadata").get("keyId").asString();
            assertThat(browser("GET",path,admin[0],"").body()).contains(id,bound).doesNotContain("clientSecret");
            assertThat(browser("DELETE",path+"/"+id,admin[0],"").statusCode()).isEqualTo(403);
            assertThat(browser("DELETE",path+"/"+id,admin[0],"",ui).statusCode()).isEqualTo(204);
            assertThat(browser("DELETE",path+"/"+id,admin[0],"",ui).statusCode()).isEqualTo(204);
            assertThat(browser("GET",pools,"","",machine).statusCode()).isEqualTo(401);
            assertThat(browser("GET",pools+"/"+bound+"/keys",admin[0],"").body()).contains(keyId);
            var config = config();
            try (var conn = DriverManager.getConnection(config.jdbcUrl(), config.jdbcUsername(), config.jdbcPassword());
                 var query = conn.prepareStatement("SELECT COUNT(*) FROM dist_auth_audit WHERE action_name='PROVISIONER_REVOKED' AND target_id=?")) {
                query.setString(1, id);
                try (var rows = query.executeQuery()) {
                    rows.next();
                    assertThat(rows.getInt(1)).isOne();
                }
            }
        }
    }

    private HttpResponse<String> exchange(String id, String secret) throws Exception {
        String pair = java.util.Base64.getEncoder().encodeToString((id + ":" + secret).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return browser("POST", "/token", "", "grant_type=client_credentials", "Content-Type",
                "application/x-www-form-urlencoded", "Authorization", "Basic " + pair);
    }
}
