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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

import io.vertx.core.http.Cookie;
import io.vertx.core.http.CookieSameSite;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import org.citrusframework.distribution.auth.SessionService;
import org.citrusframework.distribution.store.JdbcBrowserSessionStore;

import static org.citrusframework.distribution.coordinator.DistributionCoordinatorVerticle.writeJson;

final class BrowserSessionRoutes {
    static final String SESSION = "CTD_SESSION";
    static final String REMEMBER = "CTD_REMEMBER";
    private final SessionService sessions;
    // Bound outstanding BCrypt work before it enters the shared Vert.x worker queue.
    final SignInDiagnostics diagnostics = new SignInDiagnostics();

    private final Semaphore loginSlots = new Semaphore(4);
    private final boolean allowInsecureHttp;

    BrowserSessionRoutes(SessionService sessions) {
        this(sessions, false);
    }

    BrowserSessionRoutes(SessionService sessions, boolean allowInsecureHttp) {
        this.sessions = sessions;
        this.allowInsecureHttp = allowInsecureHttp;
    }

    void mount(Router router) {
        router.post("/api/authenticate").handler(ctx -> {
            String type = ctx.request().getHeader("Content-Type");
            if (type == null || !"application/x-www-form-urlencoded".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
                writeJson(ctx, 415, Map.of("error", "Expected a login form"));
            } else if (!sameOrigin(ctx, false)) {
                forbidden(ctx);
            } else {
                ctx.next();
            }
        });
        router.post("/api/authenticate").handler(BodyHandler.create().setBodyLimit(8192).setHandleFileUploads(false))
                .handler(this::login);
        router.get("/api/account").handler(ctx -> {
            String session = cookie(ctx, SESSION);
            execute(ctx, () -> sessions.account(session), account -> writeJson(ctx, 200, account));
        });
        router.post("/api/session/activity").handler(ctx -> mutate(ctx, false));
        router.post("/api/logout").handler(ctx -> mutate(ctx, true));
        router.get("/api/session/resume").handler(ctx -> {
            String remember = cookie(ctx, REMEMBER);
            execute(ctx, () -> sessions.prepareResume(remember), token -> writeJson(ctx, 200, token == null
                    ? Map.of("available", false) : Map.of("available", true, "resumeToken", token)));
        });
        router.post("/api/session/resume").handler(ctx -> {
            if (!sameOrigin(ctx, true)) {
                forbidden(ctx);
                return;
            }
            String remember = cookie(ctx, REMEMBER);
            String challenge = ctx.request().getHeader("X-Resume-Token");
            execute(ctx, () -> sessions.resume(remember, challenge), session -> {
                setCookie(ctx, SESSION, session, -1);
                ctx.response().setStatusCode(204).end();
            });
        });
    }

    void authorize(RoutingContext ctx, boolean admin, boolean mutation) {
        // Preserve the body while authorization runs off the event loop. The next body handler resumes it.
        if (mutation) {
            ctx.request().pause();
            ctx.addEndHandler(ignored -> {
                if (!ctx.request().isEnded()) {
                    ctx.request().resume();
                }
            });
        }
        String session = cookie(ctx, SESSION);
        String csrf = ctx.request().getHeader("X-CSRF-Token");
        execute(ctx, () -> {
            var account = sessions.account(session);
            if ((admin && !account.authorities().contains("ROLE_ADMIN"))
                    || (mutation && (csrf == null || !MessageDigest.isEqual(csrf.getBytes(StandardCharsets.UTF_8),
                    account.csrfToken().getBytes(StandardCharsets.UTF_8))))) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            return account;
        }, account -> {
            ctx.put("browserAccount", account);
            ctx.next();
        });
    }

    void saveRegistration(RoutingContext ctx, boolean enabled) {
        String session = cookie(ctx, SESSION);
        String csrf = ctx.request().getHeader("X-CSRF-Token");
        execute(ctx, () -> {
            sessions.changeRegistration(session, csrf, enabled);
            return Map.of("enabled", enabled);
        }, result -> writeJson(ctx, 200, result));
    }

    private void login(RoutingContext ctx) {
        var form = ctx.request().formAttributes();
        String username = form.get("username");
        String password = form.get("password");
        String choice = form.get("rememberMe");
        boolean persistent = "true".equalsIgnoreCase(choice) || "on".equalsIgnoreCase(choice)
                || "yes".equalsIgnoreCase(choice) || "1".equals(choice);
        String previous = cookie(ctx, SESSION);
        String remembered = cookie(ctx, REMEMBER);
        if (!loginSlots.tryAcquire()) {
            unavailable(ctx);
            return;
        }
        execute(ctx, () -> {
            try {
                return sessions.login(username, password, persistent, previous, remembered);
            } catch (JdbcBrowserSessionStore.Unauthorized denied) {
                diagnostics.failed();
                throw denied;
            } finally {
                loginSlots.release();
            }
        }, credentials -> {
            setCookie(ctx, SESSION, credentials.session(), -1);
            if (persistent) {
                setCookie(ctx, REMEMBER, credentials.remember(), SessionService.REMEMBER_LIFETIME.toSeconds());
            } else if (remembered != null) {
                setCookie(ctx, REMEMBER, "", 0);
            }
            ctx.response().setStatusCode(200).end();
        });
    }

    private void mutate(RoutingContext ctx, boolean logout) {
        String session = cookie(ctx, SESSION);
        String csrf = ctx.request().getHeader("X-CSRF-Token");
        String challenge = ctx.request().getHeader("X-Resume-Token");
        String remember = cookie(ctx, REMEMBER);
        if (logout && challenge != null && !sameOrigin(ctx, true)) {
            forbidden(ctx);
            return;
        }
        execute(ctx, () -> {
            if (logout && challenge != null) {
                sessions.signOutRemembered(remember, challenge);
            } else if (logout) {
                sessions.logout(session, csrf);
            } else {
                sessions.activity(session, csrf);
            }
            return null;
        }, ignored -> {
            if (logout) {
                setCookie(ctx, SESSION, "", 0);
                setCookie(ctx, REMEMBER, "", 0);
            }
            ctx.response().setStatusCode(logout ? 200 : 204).end();
        });
    }

    private static boolean sameOrigin(RoutingContext ctx, boolean required) {
        String origin = ctx.request().getHeader("Origin");
        if (origin == null) {
            return !required;
        }
        URI request = URI.create(ctx.request().absoluteURI());
        return (request.getScheme() + "://" + request.getRawAuthority()).equalsIgnoreCase(origin);
    }

    /**
     * Whether cookies get the {@code Secure} attribute. They always do, unless plain HTTP was explicitly allowed and
     * the browser did not reach the coordinator over HTTPS, directly or through a TLS-terminating proxy: browsers drop
     * {@code Secure} cookies sent over HTTP to any host other than {@code localhost}.
     */
    boolean secureCookies(RoutingContext ctx) {
        return !allowInsecureHttp || ctx.request().isSSL()
                || "https".equalsIgnoreCase(ctx.request().getHeader("X-Forwarded-Proto"));
    }

    static String cookie(RoutingContext ctx, String name) {
        Cookie cookie = ctx.request().getCookie(name);
        return cookie == null ? null : cookie.getValue();
    }

    void setCookie(RoutingContext ctx, String name, String value, long age) {
        Cookie cookie = Cookie.cookie(name, value).setPath("/").setSecure(secureCookies(ctx)).setHttpOnly(true)
                .setSameSite(CookieSameSite.LAX);
        if (age >= 0) {
            cookie.setMaxAge(age);
        }
        ctx.response().addCookie(cookie);
    }

    private static <T> void execute(RoutingContext ctx, Callable<T> task, Consumer<T> success) {
        ctx.response().putHeader("Cache-Control", "no-store");
        ctx.vertx().executeBlocking(task, false).onSuccess(success::accept).onFailure(error -> {
            if (error instanceof JdbcBrowserSessionStore.Unauthorized) {
                writeJson(ctx, 401, Map.of("error", "Authentication required"));
            } else if (error instanceof JdbcBrowserSessionStore.Forbidden) {
                forbidden(ctx);
            } else {
                unavailable(ctx);
            }
        });
    }

    private static void forbidden(RoutingContext ctx) {
        ctx.response().putHeader("Cache-Control", "no-store");
        writeJson(ctx, 403, Map.of("error", "Forbidden"));
    }

    private static void unavailable(RoutingContext ctx) {
        ctx.response().putHeader("Cache-Control", "no-store").putHeader("Retry-After", "1");
        writeJson(ctx, 503, Map.of("error", "Sign-in service temporarily unavailable"));
    }
}
