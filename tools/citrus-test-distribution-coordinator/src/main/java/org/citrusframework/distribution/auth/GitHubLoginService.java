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

package org.citrusframework.distribution.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.oauth2.OAuth2Auth;
import io.vertx.ext.auth.oauth2.OAuth2AuthorizationURL;
import io.vertx.ext.auth.oauth2.OAuth2Options;
import io.vertx.ext.auth.oauth2.OAuth2FlowType;
import io.vertx.ext.auth.oauth2.Oauth2Credentials;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.store.JdbcBrowserSessionStore;
import org.citrusframework.distribution.store.JdbcProviderStore;
import tools.jackson.databind.JsonNode;

/** Adapts GitHubOAuth2UserService and GitHubUserReplicator from FX Citrus Simulator 5ab55399e. */
public final class GitHubLoginService implements AutoCloseable {
    public record Endpoints(String site, String api) {
        public static final Endpoints GITHUB = new Endpoints("https://github.com", "https://api.github.com");
    }

    public record Start(String location, String state, String browser) {
        @Override public String toString() { return "GitHub login attempt"; }
    }

    private final io.vertx.core.WorkerExecutor providerWorkers;
    private final java.util.concurrent.Semaphore callbackSlots = new java.util.concurrent.Semaphore(4);
    private final Vertx vertx;
    private final JdbcProviderStore store;
    private final ProviderSettingsService settings;
    private final Endpoints endpoints;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public GitHubLoginService(Vertx vertx, JdbcProviderStore store, ProviderSettingsService settings, Endpoints endpoints) {
        this.vertx = vertx;
        providerWorkers = vertx.createSharedWorkerExecutor("ctd-github-io", 4);
        this.store = store;
        this.settings = settings;
        this.endpoints = endpoints;
    }

    private OAuth2Auth client(JdbcProviderStore.Settings config) {
        String secret = settings.decrypt(config.encryptedSecret());
        if (!config.enabled() || secret == null || config.clientId() == null || settings.callback() == null) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        return OAuth2Auth.create(vertx, new OAuth2Options().setSite(endpoints.site())
                .setAuthorizationPath("/login/oauth/authorize").setTokenPath("/login/oauth/access_token")
                .setClientId(config.clientId()).setClientSecret(secret).setHeaders(new JsonObject().put("Accept", "application/json")));
    }

    public Start begin(boolean remember) {
        var config = store.read();
        var client = client(config);
        try {
            String state = SessionService.randomToken();
            String browser = SessionService.randomToken();
            String url = client.authorizeURL(new OAuth2AuthorizationURL().setState(state).setRedirectUri(settings.callback())
                    .setScopes(List.of("read:user", "user:email", "read:org")));
            store.begin(SessionService.digest(state), SessionService.digest(browser), config.generation(), remember, 600000);
            return new Start(url, state, browser);
        } finally {
            client.close();
        }
    }

    private record Callback(JdbcProviderStore.Settings config, boolean remember) {}
    private record Profile(String id, String email, String name) {}

    public io.vertx.core.Future<SessionService.Credentials> complete(String state, String browser, String code,
            String previousSession, String previousRemember) {
        if (!callbackSlots.tryAcquire()) return io.vertx.core.Future.failedFuture(new JdbcBrowserSessionStore.Forbidden());
        return vertx.executeBlocking(() -> validateCallback(state, browser, code), false)
                .compose(callback -> providerWorkers.executeBlocking(() -> lookup(callback.config(), code), false)
                        .compose(profile -> vertx.executeBlocking(() -> finish(callback, profile, previousSession, previousRemember), false)))
                .onComplete(done -> callbackSlots.release());
    }

    private Callback validateCallback(String state, String browser, String code) {
        if (state == null || browser == null) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        var attempt = store.consume(SessionService.digest(state), SessionService.digest(browser));
        if (code == null || code.isBlank()) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        var config = store.read();
        if (attempt.generation() != config.generation()) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        return new Callback(config, attempt.remember());
    }

    private Profile lookup(JdbcProviderStore.Settings config, String code) throws Exception {
        var client = client(config);
        try {
            var user = client.authenticate(new Oauth2Credentials().setFlow(OAuth2FlowType.AUTH_CODE).setCode(code).setRedirectUri(settings.callback()))
                    .toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
            String access = user.principal().getString("access_token");
            if (access == null || access.isBlank()) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            JsonNode profile = api("/user", access);
            String email = null;
            for (var entry : pages("/user/emails?per_page=100", access)) {
                if (entry.path("primary").isBoolean() && entry.path("primary").asBoolean()
                        && entry.path("verified").isBoolean() && entry.path("verified").asBoolean()) {
                    if (email != null) {
                        throw new JdbcBrowserSessionStore.Forbidden();
                    }
                    email = entry.path("email").asString("");
                }
            }
            if (email == null || email.isBlank() || !profile.path("id").isIntegralNumber()) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            if (!config.organizations().isEmpty()) {
                boolean member = false;
                for (var org : pages("/user/orgs?per_page=100", access)) {
                    member |= config.organizations().stream().anyMatch(allowed -> allowed.equalsIgnoreCase(org.path("login").asString("")));
                }
                if (!member) {
                    throw new JdbcBrowserSessionStore.Forbidden();
                }
            }
            String name = profile.path("name").asString("");
            if (name.isBlank()) {
                name = profile.path("login").asString("");
            }
            return new Profile(profile.get("id").asString(), email, name);
        } finally {
            client.close();
        }
    }

    private SessionService.Credentials finish(Callback callback, Profile profile, String previousSession, String previousRemember) {
        String session = SessionService.randomToken();
        String remember = callback.remember() ? SessionService.randomToken() : null;
        store.complete(callback.config().generation(), profile.id(), profile.email(), profile.name(), SessionService.digest(session),
                SessionService.digest(SessionService.csrf(session)), SessionService.digest(remember),
                Duration.ofMinutes(30).toMillis(), SessionService.REMEMBER_LIFETIME.toMillis(),
                SessionService.digest(previousSession), SessionService.digest(previousRemember));
        return new SessionService.Credentials(session, remember);
    }

    private List<JsonNode> pages(String path, String access) throws Exception {
        var entries = new java.util.ArrayList<JsonNode>();
        for (int page = 1; ; page++) {
            var response = request(page == 1 ? path : path + "&page=" + page, access);
            DistributionJson.mapper().readTree(response.body()).forEach(entries::add);
            if (response.headers().allValues("Link").stream().noneMatch(link -> link.contains("rel=\"next\""))) return entries;
        }
    }

    private JsonNode api(String path, String access) throws Exception {
        return DistributionJson.mapper().readTree(request(path, access).body());
    }

    private HttpResponse<String> request(String path, String access) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(endpoints.api() + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + access).header("Accept", "application/vnd.github+json").build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        return response;
    }

    @Override
    public void close() {
        providerWorkers.close();
        http.close();
    }
}
