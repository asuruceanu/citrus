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

import java.util.Map;
import java.time.Instant;
import java.util.concurrent.Semaphore;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.Callable;

import io.vertx.core.Future;
import io.vertx.ext.web.Route;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import org.citrusframework.distribution.auth.AccountService;
import org.citrusframework.distribution.auth.LocalPasswordPolicy;
import org.citrusframework.distribution.auth.InvalidAccountField;
import org.citrusframework.distribution.auth.ApiCredentialService;
import org.citrusframework.distribution.auth.SessionService;
import org.citrusframework.distribution.auth.ProviderSettingsService;
import org.citrusframework.distribution.auth.GitHubLoginService;
import org.citrusframework.distribution.store.JdbcAccountStore;
import org.citrusframework.distribution.store.JdbcBrowserSessionStore;
import tools.jackson.core.JacksonException;

import static org.citrusframework.distribution.coordinator.DistributionCoordinatorVerticle.JSON_REQUEST_READER;
import static org.citrusframework.distribution.coordinator.DistributionCoordinatorVerticle.writeJson;

/** Public routes used by the first-run welcome page. */
final class AccountRoutes {
    private final AccountService accounts;

    private final BrowserSessionRoutes browserSessions;
    final ApiCredentialService credentials;
    private final ProviderSettingsService providers;
    private final GitHubLoginService github;
    private final org.citrusframework.distribution.store.JdbcProvisionerStore provisioners;
    private final org.citrusframework.distribution.store.JdbcAutoscalerKeyStore autoscalerKeys;
    private final Semaphore registrationSlots = new Semaphore(2);
    private final Semaphore exchangeSlots;

    AccountRoutes(AccountService accounts, BrowserSessionRoutes browserSessions, ApiCredentialService credentials,
                  ProviderSettingsService providers, GitHubLoginService github, org.citrusframework.distribution.store.JdbcProvisionerStore provisioners,
                  org.citrusframework.distribution.store.JdbcAutoscalerKeyStore autoscalerKeys, int maxConcurrentTokenExchanges) {
        this.exchangeSlots = new Semaphore(maxConcurrentTokenExchanges);
        this.provisioners = provisioners;
        this.autoscalerKeys = autoscalerKeys;
        this.providers = providers;
        this.github = github;
        this.credentials = credentials;
        this.browserSessions = browserSessions;
        this.accounts = accounts;
    }

    void mount(Router router) {
        browserSessions.mount(router);
        mountUserManagement(router);
        mountCredentials(router);
        mountProvisioners(router);
        mountAutoscalerKeys(router);
        mountProviders(router);
        router.get("/internal/setup-ready").handler(ctx -> ctx.vertx().executeBlocking(accounts::isSetup, false)
                .onSuccess(initialized -> ctx.response().setStatusCode(initialized ? 204 : 503).end())
                .onFailure(unavailable -> ctx.response().setStatusCode(503).end()));
        router.get("/api/setup/status").handler(ctx -> respond(ctx, accounts::isSetup));
        router.get("/api/auth/info").handler(ctx -> respond(ctx, () -> Map.of(
                "registration", Map.of("enabled", accounts.registrationEnabled()), "github", Map.of("enabled", providers.read().available()))));
        router.post("/api/setup/admin").handler(ctx -> {
            if ("1".equals(ctx.request().getHeader("X-CTD-Public-Proxy"))) ctx.response().setStatusCode(403).end();
            else ctx.next();
        }).handler(AccountRoutes::requireJson);
        jsonBody(router.post("/api/setup/admin")).handler(ctx -> respond(ctx, () -> register(ctx.body().asString(), true)));
        router.post("/api/register").handler(AccountRoutes::requireJson);
        jsonBody(router.post("/api/register")).handler(ctx -> {
            if (!registrationSlots.tryAcquire()) {
                ctx.response().putHeader("Retry-After", "1");
                writeJson(ctx, 503, Map.of("error", "Registration service busy"));
                return;
            }
            respond(ctx, () -> register(ctx.body().asString(), false), 200)
                    .onComplete(ignored -> registrationSlots.release());
        });
        router.put("/api/admin/registration").handler(ctx -> browserSessions.authorize(ctx, true, true)).handler(AccountRoutes::requireJson);
        jsonBody(router.put("/api/admin/registration")).handler(ctx -> {
            try {
                var input = parse(ctx.body().asString(), RegistrationSetting.class);
                if (input.enabled() == null) {
                    throw new IllegalArgumentException();
                }
                browserSessions.saveRegistration(ctx, input.enabled());
            } catch (IllegalArgumentException e) {
                writeJson(ctx, 400, Map.of("error", "Expected a boolean enabled field"));
            }
        });
    }

    private void mountProviders(Router router) {
        String path = "/api/admin/authentication-providers/github";
        router.get(path).handler(ctx -> browserSessions.authorize(ctx, true, false)).handler(ctx -> respond(ctx, providers::read));
        router.patch(path).handler(ctx -> browserSessions.authorize(ctx, true, true)).handler(AccountRoutes::requireJson);
        jsonBody(router.patch(path)).handler(ctx -> respond(ctx, () -> providers.save(caller(ctx).id(),
                parse(ctx.body().asString(), ProviderSettingsService.Patch.class))));
        router.get("/oauth2/authorization/github").handler(ctx -> {
            boolean remember = Boolean.parseBoolean(ctx.request().getParam("rememberMe"));
            ctx.response().putHeader("Cache-Control", "no-store");
            ctx.vertx().executeBlocking(() -> github.begin(remember), false).onSuccess(start -> {
                browserSessions.setCookie(ctx, "CTD_GH_" + start.state(), start.browser(), 600);
                ctx.redirect(start.location());
            }).onFailure(error -> githubFailure(ctx));
        });
        router.get("/login/oauth2/code/github").handler(ctx -> {
            ctx.response().putHeader("Cache-Control", "no-store");
            String state = ctx.request().getParam("state");
            if (state == null || !state.matches("[A-Za-z0-9_-]{43}")) {
                githubFailure(ctx);
                return;
            }
            String cookie = "CTD_GH_" + state;
            String browser = BrowserSessionRoutes.cookie(ctx, cookie);
            String code = ctx.request().getParam("error") == null ? ctx.request().getParam("code") : null;
            String oldSession = BrowserSessionRoutes.cookie(ctx, BrowserSessionRoutes.SESSION);
            String oldRemember = BrowserSessionRoutes.cookie(ctx, BrowserSessionRoutes.REMEMBER);
            browserSessions.setCookie(ctx, cookie, "", 0);
            github.complete(state, browser, code, oldSession, oldRemember).onSuccess(result -> {
                browserSessions.setCookie(ctx, BrowserSessionRoutes.SESSION, result.session(), -1);
                browserSessions.setCookie(ctx, BrowserSessionRoutes.REMEMBER, result.remember() == null ? "" : result.remember(),
                        result.remember() == null ? 0 : SessionService.REMEMBER_LIFETIME.toSeconds());
                ctx.redirect("/ui/index.html");
            }).onFailure(error -> githubFailure(ctx));
        });
    }

    private void githubFailure(RoutingContext ctx) {
        browserSessions.diagnostics.failed();
        ctx.redirect("/ui/index.html#/login?error=github");
    }

    private record ProvisionerInput(String name, Set<String> poolIds, Set<String> poolNames) { }

    private void mountProvisioners(Router router) {
        String path = "/api/admin/provisioner-credentials";
        router.get(path).handler(ctx -> browserSessions.authorize(ctx,true,false))
                .handler(ctx -> respond(ctx, () -> provisioners.list(caller(ctx).id())));
        router.post(path).handler(ctx -> browserSessions.authorize(ctx,true,true)).handler(AccountRoutes::requireJson);
        jsonBody(router.post(path)).handler(ctx -> respond(ctx, () -> {
            var input=parse(ctx.body().asString(),ProvisionerInput.class);
            var issued=provisioners.issue(caller(ctx).id(),input.name(),input.poolIds()==null ? Set.of() : input.poolIds(),
                    input.poolNames()==null ? Set.of() : input.poolNames());
            return Map.of("clientId",issued.clientId(),"clientSecret",issued.clientSecret());
        }));
        router.delete(path+"/:id").handler(ctx -> browserSessions.authorize(ctx,true,true)).handler(ctx -> respond(ctx, () -> {
            provisioners.revoke(caller(ctx).id(),ctx.pathParam("id"));
            return null;
        },204));
    }

    private record AutoscalerKeyInput(String name, Set<String> poolIds) { }

    private void mountAutoscalerKeys(Router router) {
        String path = "/api/admin/autoscaler-keys";
        router.get(path).handler(ctx -> browserSessions.authorize(ctx, true, false))
                .handler(ctx -> respond(ctx, () -> autoscalerKeys.list(caller(ctx).id())));
        router.post(path).handler(ctx -> browserSessions.authorize(ctx, true, true)).handler(AccountRoutes::requireJson);
        jsonBody(router.post(path)).handler(ctx -> respond(ctx, () -> issueAutoscalerKey(caller(ctx).id(),
                parse(ctx.body().asString(), AutoscalerKeyInput.class))));
        router.delete(path + "/:id").handler(ctx -> browserSessions.authorize(ctx, true, true)).handler(ctx -> respond(ctx, () -> {
            autoscalerKeys.revoke(caller(ctx).id(), ctx.pathParam("id"));
            return null;
        }, 204));
    }

    /** The only response that ever carries the key itself. */
    private Map<String, String> issueAutoscalerKey(String actor, AutoscalerKeyInput input) {
        var secret = RegistrationKeyCrypto.generateSecret(RegistrationKeyCrypto.AUTOSCALER_KEY_KIND);
        try {
            String id = autoscalerKeys.issue(actor, input.name(), input.poolIds() == null ? Set.of() : input.poolIds(),
                    secret.keyPrefix(), secret.sha256Hex());
            return Map.of("id", id, "keyPrefix", secret.keyPrefix(), "key", secret.secretKey());
        } catch (NoSuchElementException unknownPool) {
            throw new InvalidAccountField("poolIds", "A selected pool no longer exists.");
        }
    }

    private record CredentialInput(String name, String scopeMode, Set<String> permissions, Instant expiresAt) { }

    private void mountCredentials(Router router) {
        String path = "/api/account/api-credentials";
        router.get(path).handler(ctx -> browserSessions.authorize(ctx, false, false))
                .handler(ctx -> respond(ctx, () -> credentials.list(caller(ctx).id())));
        router.post(path).handler(ctx -> browserSessions.authorize(ctx, false, true)).handler(AccountRoutes::requireJson);
        jsonBody(router.post(path)).handler(ctx -> respond(ctx, () -> {
            var input = parse(ctx.body().asString(), CredentialInput.class);
            return credentials.create(caller(ctx).id(), input.name(), input.scopeMode(), input.permissions(), input.expiresAt());
        }));
        router.post(path + "/:id/rotate").handler(ctx -> browserSessions.authorize(ctx, false, true))
                .handler(ctx -> respond(ctx, () -> credentials.rotate(caller(ctx).id(), ctx.pathParam("id"))));
        router.delete(path + "/:id").handler(ctx -> browserSessions.authorize(ctx, false, true))
                .handler(ctx -> respond(ctx, () -> {
                    credentials.revoke(caller(ctx).id(), ctx.pathParam("id"));
                    return null;
                }));
        router.post("/token").handler(ctx -> {
            String type = ctx.request().getHeader("Content-Type");
            if (type == null || !"application/x-www-form-urlencoded".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
                writeJson(ctx, 415, Map.of("error", "Expected a token form"));
            } else {
                ctx.next();
            }
        });
        jsonBody(router.post("/token")).handler(ctx -> {
            if (!exchangeSlots.tryAcquire()) {
                ctx.response().putHeader("Retry-After", "1");
                writeJson(ctx, 503, Map.of("error", "Token service busy"));
                return;
            }
            String auth = ctx.request().getHeader("Authorization");
            String grant = ctx.request().formAttributes().get("grant_type");
            respond(ctx, () -> {
                try {
                    return credentials.exchange(auth, grant);
                } finally {
                    exchangeSlots.release();
                }
            });
        });
    }

    private record Profile(String firstName, String lastName) { }
    private record Password(String currentPassword, String newPassword) { }
    private record EditUser(String firstName, String lastName, Set<String> authorities, Boolean activated, String password) { }

    private static JdbcBrowserSessionStore.Account caller(RoutingContext ctx) {
        return ctx.get("browserAccount");
    }

    private void mountUserManagement(Router router) {
        router.post("/api/account").handler(ctx -> browserSessions.authorize(ctx, false, true)).handler(AccountRoutes::requireJson);
        jsonBody(router.post("/api/account")).handler(ctx -> respond(ctx, () -> {
            var profile = parse(ctx.body().asString(), Profile.class);
            accounts.saveProfile(caller(ctx).id(), profile.firstName(), profile.lastName());
            return null;
        }));
        router.post("/api/account/change-password").handler(ctx -> browserSessions.authorize(ctx, false, true)).handler(AccountRoutes::requireJson);
        jsonBody(router.post("/api/account/change-password")).handler(ctx -> respond(ctx, () -> {
            if (!caller(ctx).canChangePassword()) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            var change = parse(ctx.body().asString(), Password.class);
            if (change.currentPassword() == null || !accounts.changePassword(caller(ctx).id(), change.currentPassword(), change.newPassword())) {
                throw new InvalidAccountField("currentPassword", "Your current password is incorrect.");
            }
            return null;
        }));
        router.get("/api/users").handler(ctx -> browserSessions.authorize(ctx, true, false))
                .handler(ctx -> respond(ctx, () -> accounts.users(caller(ctx).id())));
        router.put("/api/users/:id").handler(ctx -> browserSessions.authorize(ctx, true, true)).handler(AccountRoutes::requireJson);
        jsonBody(router.put("/api/users/:id")).handler(ctx -> respond(ctx, () -> {
            var edit = parse(ctx.body().asString(), EditUser.class);
            return accounts.editUser(caller(ctx).id(), ctx.pathParam("id"), edit.firstName(), edit.lastName(), edit.authorities(),
                    edit.activated(), edit.password());
        }));
        router.delete("/api/users/:id").handler(ctx -> browserSessions.authorize(ctx, true, true))
                .handler(ctx -> respond(ctx, () -> {
                    accounts.deleteAccount(caller(ctx).id(), ctx.pathParam("id"));
                    return null;
                }));
    }

    static Route jsonBody(Route route) {
        return route.handler(BodyHandler.create().setBodyLimit(8192).setHandleFileUploads(false));
    }

    static void requireJson(RoutingContext ctx) {
        String type = ctx.request().getHeader("Content-Type");
        if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
            writeJson(ctx, 415, Map.of("error", "Expected application/json"));
        } else {
            ctx.next();
        }
    }

    private record RegistrationSetting(Boolean enabled) { }

    private record Registration(String email, String password, String firstName, String lastName) {
        @Override
        public String toString() {
            return "Setup registration";
        }
    }

    static <T> T parse(String body, Class<T> type) {
        try {
            T input = body == null ? null : JSON_REQUEST_READER.forType(type).readValue(body);
            if (input == null) {
                throw new IllegalArgumentException("Expected a JSON object");
            }
            return input;
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid JSON");
        }
    }

    private Map<String, String> register(String body, boolean initial) {
        var input = parse(body, Registration.class);
        var issued = initial ? accounts.createInitialAdmin(input.email(), input.password(), input.firstName(), input.lastName())
                : accounts.registerMember(input.email(), input.password(), input.firstName(), input.lastName());
        if (!initial && issued.isEmpty()) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        return issued.map(result -> Map.of("clientId", result.clientId(), "clientSecret", result.clientSecret()))
                .orElseThrow(() -> new JdbcAccountStore.Conflict("Setup is complete"));
    }

    private static void respond(RoutingContext ctx, Callable<?> action) {
        respond(ctx, action, 200);
    }

    private static Future<?> respond(RoutingContext ctx, Callable<?> action, int success) {
        ctx.response().putHeader("Cache-Control", "no-store");
        return ctx.vertx().executeBlocking(action, false).onSuccess(result -> {
            if (result == null) {
                ctx.response().setStatusCode(success).end();
            } else {
                writeJson(ctx, 200, result);
            }
        }).onFailure(error -> {
            if (error instanceof JdbcBrowserSessionStore.Unauthorized) {
                writeJson(ctx, 401, Map.of("error", "Invalid credentials"));
            } else if (error instanceof JdbcBrowserSessionStore.Forbidden || error instanceof SecurityException) {
                writeJson(ctx, 403, Map.of("error", "Forbidden"));
            } else if (error instanceof JdbcAccountStore.EmailAlreadyUsed) {
                writeJson(ctx, 409, Map.of("field", "email", "error", "Email already in use"));
            } else if (error instanceof JdbcAccountStore.Conflict) {
                writeJson(ctx, 409, Map.of("error", error.getMessage()));
            } else if (error instanceof NoSuchElementException) {
                writeJson(ctx, 404, Map.of("error", "Not found"));
            } else if (error instanceof InvalidAccountField invalid) {
                writeJson(ctx, 400, Map.of("field", invalid.field(), "error", invalid.getMessage()));
            } else if (error instanceof LocalPasswordPolicy.InvalidPassword policy) {
                writeJson(ctx, 400, Map.of("error", policy.getMessage(), "field", ctx.normalizedPath().endsWith("/change-password") ? "newPassword" : "password"));
            } else if (error instanceof IllegalArgumentException) {
                writeJson(ctx, 400, Map.of("error", "Invalid account request"));
            } else {
                ctx.response().putHeader("Retry-After", "1");
                writeJson(ctx, 503, Map.of("error", "Account store unavailable"));
            }
        });
    }
}
