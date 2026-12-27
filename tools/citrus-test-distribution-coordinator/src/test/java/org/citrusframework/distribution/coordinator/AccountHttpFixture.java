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
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import java.util.concurrent.TimeUnit;

import org.citrusframework.distribution.config.DistributionJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

abstract class AccountHttpFixture {
    protected String baseUrl;
    @TempDir
    Path directory;

    protected HttpClient client = HttpClient.newHttpClient();

    protected DistributionCoordinatorConfig config() {
        return DistributionCoordinatorConfig.builder().port(0).cacheDir(directory.resolve("cache"))
                .jdbcUrl("jdbc:hsqldb:file:" + directory.resolve("db") + ";shutdown=true").build();
    }

    /** Runs the body with the fake on-demand worker provider installed. */
    protected <T> T withFakeProvider(Callable<T> body) throws Exception {
        var services = Files.createDirectories(directory.resolve("providers/META-INF/services"));
        Files.writeString(services.resolve("org.citrusframework.distribution.provisioning.WorkerProvisioner"),
                FakeWorkerProvisioner.class.getName());
        ClassLoader parent = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new java.net.URL[]{directory.resolve("providers").toUri().toURL()}, parent)) {
            Thread.currentThread().setContextClassLoader(loader);
            return body.call();
        } finally {
            Thread.currentThread().setContextClassLoader(parent);
        }
    }

    protected HttpRequest registration(DistributionCoordinatorServer server, String body) {
        return HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/setup/admin"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    protected void assertStatus(DistributionCoordinatorServer server, boolean completed) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(server.baseUrl() + "/api/setup/status")).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        assertThat(response.body()).isEqualTo(Boolean.toString(completed));
    }

    protected HttpResponse<String> browser(String method, String path, String cookies, String body, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + path)).header("Cookie", cookies);
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return client.send(request.method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> login(String password, boolean remember) throws Exception {
        return browser("POST", "/api/authenticate", "", "username=ADMIN%40example.org&password=" + password
                + (remember ? "&rememberMe=true" : ""), "Content-Type", "application/x-www-form-urlencoded");
    }

    protected String cookie(HttpResponse<String> response, String name) {
        return response.headers().allValues("Set-Cookie").stream().filter(v -> v.startsWith(name + "="))
                .findFirst().orElseThrow().split(";", 2)[0];
    }

    protected String field(HttpResponse<String> response, String name) {
        assertThat(response.statusCode()).isEqualTo(200);
        return DistributionJson.mapper().readTree(response.body()).get(name).asString();
    }

    protected HttpResponse<String> toggle(String session, String csrf, String body) throws Exception {
        return browser("PUT", "/api/admin/registration", session, body, "Content-Type", "application/json", "X-CSRF-Token", csrf);
    }

    protected HttpResponse<String> registerMember(String body) throws Exception {
        return browser("POST", "/api/register", "", body, "Content-Type", "application/json");
    }

    protected void assertPublicRegistration(boolean enabled) throws Exception {
        var info = browser("GET", "/api/auth/info", "", "");
        assertThat(info.statusCode()).isEqualTo(200);
        var json = DistributionJson.mapper().readTree(info.body());
        assertThat(json.get("registration").get("enabled").asBoolean()).isEqualTo(enabled);
        assertThat(json.get("github").get("enabled").asBoolean()).isFalse();
    }

    protected String[] adminHeaders(DistributionCoordinatorServer server) throws Exception {
        baseUrl = server.baseUrl();
        assertThat(client.send(registration(server, """
                {"email":"admin@example.org","password":"Team-Fixture1234"}
                """), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        String session = cookie(login("Team-Fixture1234", false), "CTD_SESSION");
        return new String[]{session, field(browser("GET", "/api/account", session, ""), "csrfToken")};
    }
}
