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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

import io.vertx.ext.web.RoutingContext;
import org.citrusframework.distribution.auth.ApiCredentialService;
import org.citrusframework.distribution.auth.PermissionPolicy;
import org.citrusframework.distribution.auth.SessionService;
import org.citrusframework.distribution.store.JdbcAutoscalerKeyStore;
import org.citrusframework.distribution.store.JdbcBrowserSessionStore;
import org.citrusframework.distribution.store.JdbcStagingStore;

/** Applies the caller-type boundary before checking permissions and specific run ownership. */
final class DistributionAccess {
    record Caller(String owner, String kind, Set<String> grants, String bearerHash, long expiresAt) {
        boolean machine() { return !"BROWSER".equals(kind); }
    }
    private final SessionService sessions;
    private final ApiCredentialService credentials;
    private final JdbcAutoscalerKeyStore autoscalerKeys;
    final JdbcStagingStore staging;
    final org.citrusframework.distribution.store.JdbcProvisionerStore provisioners;

    DistributionAccess(SessionService sessions, ApiCredentialService credentials, JdbcStagingStore staging,
            org.citrusframework.distribution.store.JdbcProvisionerStore provisioners, JdbcAutoscalerKeyStore autoscalerKeys) {
        this.autoscalerKeys = autoscalerKeys;
        this.provisioners = provisioners;
        this.sessions = sessions;
        this.credentials = credentials;
        this.staging = staging;
    }

    Caller check(RoutingContext ctx) {
        String path = ctx.normalizedPath();
        String method = ctx.request().method().name();
        String auth = ctx.request().getHeader("Authorization");
        Caller caller;
        if (auth != null) {
            if (!auth.startsWith("Bearer ")) throw new JdbcBrowserSessionStore.Unauthorized();
            String token = auth.substring(7);
            if (token.startsWith(RegistrationKeyCrypto.AUTOSCALER_KEY_KIND)) return autoscaler(token, method, path);
            var identity = credentials.resolve(token);
            caller = new Caller(identity.clientId(), identity.kind(), identity.permissions(), SessionService.digest(token), identity.expiresAt());
        } else {
            var account = sessions.account(BrowserSessionRoutes.cookie(ctx, BrowserSessionRoutes.SESSION));
            if (!method.equals("GET")) {
                String csrf = ctx.request().getHeader("X-CSRF-Token");
                if (csrf == null || !MessageDigest.isEqual(csrf.getBytes(StandardCharsets.UTF_8),
                        account.csrfToken().getBytes(StandardCharsets.UTF_8))) throw new JdbcBrowserSessionStore.Forbidden();
            }
            String role = account.authorities().iterator().next().substring(5);
            caller = new Caller("user:" + account.id(), "BROWSER", PermissionPolicy.grants(role), null, account.idleExpiresAt());
        }
        if (caller.machine()) {
            if ("PROVISIONER".equals(caller.kind())) {
                String base = "/api/v1/agent-pools";
                if (path.equals(base) && (method.equals("GET") || method.equals("POST"))) {
                    require(caller,"pools.manage");
                    return caller;
                }
                if (!path.startsWith(base + "/")) throw new JdbcBrowserSessionStore.Forbidden();
                String[] parts = path.substring(base.length()+1).split("/");
                if (!provisioners.pools(caller.owner()).contains(parts[0])) throw new JdbcBrowserSessionStore.Forbidden();
                if (parts.length == 1 && (method.equals("GET") || method.equals("PUT"))) require(caller,"pools.manage");
                else if (parts.length == 2 && parts[1].equals("keys") && (method.equals("GET") || method.equals("POST"))) require(caller,"pools.keys");
                else throw new JdbcBrowserSessionStore.Forbidden();
                return caller;
            }
            if (!"ACCOUNT".equals(caller.kind())) throw new JdbcBrowserSessionStore.Forbidden();
            if (path.equals("/api/v1/sessions") && method.equals("POST") || path.equals("/api/v1/history/durations") && method.equals("POST")) {
                require(caller, "runs.submit");
                return caller;
            }
            String[] parts = path.split("/", 6);
            if (parts.length < 5 || !parts[3].equals("sessions") || !staging.owns(caller.owner(), parts[4])) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
            String operation = parts.length == 5 ? "" : parts[5];
            if (method.equals("GET") && (operation.isEmpty() || operation.equals("placement") || operation.equals("maven-submission") || operation.equals("events") || operation.startsWith("test-logs") || operation.startsWith("test-log-blobs/")
                    || operation.startsWith("partitions/") || operation.startsWith("output-blobs/"))) {
                require(caller, "runs.read");
            } else if (method.equals("DELETE") && operation.startsWith("test-log-blobs/")) {
                require(caller, "runs.submit");
            } else if (method.equals("POST") && Set.of("work","local-tests","complete","abort","cache/missing","resume","lease").contains(operation)
                    || method.equals("PUT") && operation.startsWith("cache/blobs/")
                    || (method.equals("PUT") || method.equals("DELETE")) && operation.startsWith("worker-demand/")) {
                require(caller, "runs.submit");
            } else {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
        } else {
            String grant = browserGrant(method,path);
            require(caller, grant);
            if (path.matches("/api/v1/sessions/[^/]+/(work|local-tests|complete)") && !staging.owns(caller.owner(),path.split("/")[4])) {
                throw new JdbcBrowserSessionStore.Forbidden();
            }
        }
        return caller;
    }

    /** An autoscaler key reads the demand of its own pools. Everything else is refused here, so it holds no grants. */
    private Caller autoscaler(String key, String method, String path) {
        var identity = autoscalerKeys.resolve(RegistrationKeyCrypto.sha256Hex(key));
        if (!method.equals("GET") || identity.poolIds().stream()
                .noneMatch(pool -> path.equals("/api/v1/agent-pools/" + pool + "/demand"))) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        // The key does not expire; revoking it is what ends it.
        return new Caller("autoscaler:" + identity.id(), "AUTOSCALER", Set.of(), null, Long.MAX_VALUE);
    }

    private static String browserGrant(String method, String path) {
        if (path.startsWith("/api/v1/cache/") || path.contains("/cache/") || path.contains("/test-log-blobs/") && method.equals("PUT")) {
            throw new JdbcBrowserSessionStore.Forbidden();
        }
        if (path.startsWith("/api/v1/provisioning/audit") || path.endsWith("/provisioning/validate")
                || path.endsWith("/provisioning") && !method.equals("GET") || path.equals("/api/v1/provisioning/providers")) {
            return "providers.manage";
        }
        if (path.matches("/api/v1/sessions/[^/]+/(resume|lease|worker-demand/.*)")) throw new JdbcBrowserSessionStore.Forbidden();
        if (path.startsWith("/api/v1/agent-pools")) {
            if (path.contains("/keys")) return "pools.keys";
            if (method.equals("DELETE")) return "pools.delete";
            return method.equals("GET") ? "runs.read" : "pools.manage";
        }
        if (method.equals("GET")) return "runs.read";
        if (path.startsWith("/api/v1/workers/")) return method.equals("DELETE") ? "workers.delete" : "workers.manage";
        if (method.equals("DELETE")) return "runs.delete";
        if (path.endsWith("/abort")) return "runs.stop";
        if (path.startsWith("/api/v1/sessions") || path.equals("/api/v1/history/durations")) return "runs.submit";
        throw new JdbcBrowserSessionStore.Forbidden();
    }

    static void require(Caller caller, String grant) {
        if (!caller.grants().contains(grant)) throw new JdbcBrowserSessionStore.Forbidden();
    }
}
