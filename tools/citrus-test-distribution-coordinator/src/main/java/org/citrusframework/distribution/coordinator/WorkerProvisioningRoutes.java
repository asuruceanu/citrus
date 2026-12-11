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

import java.util.HashMap;
import java.util.Map;

import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import org.citrusframework.distribution.model.BuildSessionResponse;
import org.citrusframework.distribution.model.SessionStatus;
import org.citrusframework.distribution.model.TestSandbox;
import org.citrusframework.distribution.scheduler.CapabilityMatcher;
import org.citrusframework.distribution.model.WorkerDemandRequest;
import org.citrusframework.distribution.store.JdbcAccountStore;
import org.citrusframework.distribution.store.JdbcBrowserSessionStore;
import org.citrusframework.distribution.store.JdbcWorkerReservationStore.Configuration;

record WorkerProvisioningRoutes(DistributionCoordinatorVerticle http, SessionCoordinator coordinator,
                                DistributionCoordinatorConfig config) {
    record Binding(String providerId, Map<String, String> capabilities, TestSandbox testSandbox,
                   Map<String, String> settings, int maxConcurrentWorkers,
                   Long registrationTimeoutMs, long expectedRevision, Integer maxSlotsPerWorker) {
        Binding {
            settings = settings == null ? Map.of() : Map.copyOf(settings);
            capabilities = capabilities == null ? null : Map.copyOf(capabilities);
            testSandbox = testSandbox == null ? TestSandbox.DEFAULT : testSandbox;
        }

        /**
         * Partitions one worker may run at once. Docker for tests allows one: the worker cleans its test Docker after
         * every partition, which would remove what a concurrent partition is using.
         */
        int slotLimit() {
            if (maxSlotsPerWorker != null && maxSlotsPerWorker != 1 && maxSlotsPerWorker != 2) {
                throw new IllegalArgumentException("maxSlotsPerWorker must be 1 or 2");
            }
            int slots = maxSlotsPerWorker == null ? 1 : maxSlotsPerWorker;
            if (slots > 1 && testSandbox.dockerEnabled()) {
                throw new IllegalArgumentException(
                        "Docker for tests runs one partition per worker; set slots per worker to 1");
            }
            return slots;
        }
    }
    record Resume(String projectName, String gitCommit, String poolId) {}

    void mount(Router router) {
        String sessions = "/api/v1/sessions/:sessionId";
        router.get(sessions + "/placement").handler(ctx -> http.respond(ctx, 200,
                () -> coordinator.provisioning.receipt(ctx.pathParam("sessionId"))));
        router.post(sessions + "/resume").handler(ctx -> http.respond(ctx, 200, () -> {
            var request = RequestJson.parse(ctx.body().asString(), Resume.class);
            String session = ctx.pathParam("sessionId");
            synchronized (coordinator) {
                var ledger = coordinator.store().workerReservations();
                var placement = ledger.placement(session);
                if (placement == null) {
                    if (request.poolId() != null) throw new JdbcAccountStore.Conflict("Run has no selected pool");
                    var record = coordinator.store().findSession(session).orElseThrow();
                    return new BuildSessionResponse(session, record.status());
                }
                var caller = http.identity(ctx);
                config.poolUsePolicy().require(placement.receipt().poolId(), caller.owner());
                String buildSecret = ctx.request().getHeader("X-CTD-Build");
                var resumed = ledger.resume(session, caller.owner(), SessionCoordinator.ownerVerifier(ctx.request().getHeader("X-CTD-Owner")),
                        request.poolId(), request.projectName(), request.gitCommit(), now(), config.sessionLeaseMs(),
                        config.sessionAbandonmentGraceMs(), buildSecret == null ? null : SessionCoordinator.ownerVerifier(buildSecret));
                return new BuildSessionResponse(session, SessionStatus.RUNNING, resumed.receipt(), config.sessionLeaseMs());
            }
        }));
        router.post(sessions + "/lease").handler(ctx -> http.respond(ctx, 200, () -> {
            synchronized (coordinator) {
                http.verifyOwner(ctx);
                if (!coordinator.store().workerReservations().renew(ctx.pathParam("sessionId"), http.identity(ctx).owner(),
                        SessionCoordinator.ownerVerifier(ctx.request().getHeader("X-CTD-Owner")),
                        Long.parseLong(ctx.request().getHeader("X-CTD-Owner-Generation")), now(), config.sessionLeaseMs())) {
                    throw new JdbcAccountStore.Conflict("Session lease expired");
                }
                return Map.of("renewed", true);
            }
        }));
        String demand = sessions + "/worker-demand/:submissionId";
        router.put(demand).handler(ctx -> http.respond(ctx, 200, () -> {
            synchronized (coordinator) {
                http.verifyOwner(ctx);
                coordinator.provisioning.notice(ctx.pathParam("sessionId"), ctx.pathParam("submissionId"),
                        RequestJson.parse(ctx.body().asString(), WorkerDemandRequest.class));
                return Map.of("received", true);
            }
        }));
        router.delete(demand).handler(ctx -> http.respond(ctx, 200, () -> {
            synchronized (coordinator) {
                http.verifyOwner(ctx);
                coordinator.store().workerReservations().withdraw(ctx.pathParam("sessionId"), ctx.pathParam("submissionId"), now());
                return Map.of("withdrawn", true);
            }
        }));

        router.post("/api/v1/provisioning/audit/reservations/:id/reconcile").handler(ctx -> http.respond(ctx, 200, () -> {
            coordinator.provisioning.reconcileReservation(ctx.pathParam("id"), http.identity(ctx).owner());
            return Map.of("reconciled", true);
        }));

        String pool = "/api/v1/agent-pools/:poolId/provisioning";
        router.get("/api/v1/provisioning/providers").handler(ctx -> http.respond(ctx, 200, coordinator.providers::descriptors));
        router.get(pool).handler(ctx -> http.respond(ctx, 200, () -> {
            var stored = coordinator.store().findAgentPool(ctx.pathParam("poolId")).orElseThrow();
            if (stored.provisioningRevision() == null) return Map.of("mode", "independent");
            var binding = coordinator.store().workerReservations().configuration(stored.poolId(), stored.provisioningRevision());
            var caller = http.identity(ctx);
            if (caller.grants().contains("providers.manage") && !caller.machine()) {
                return Map.of("mode", "on-demand", "revision", stored.provisioningRevision(), "configuration", binding);
            }
            return Map.of("mode", "on-demand", "providerId", binding.providerId(), "maxConcurrentWorkers",
                    binding.maxConcurrentWorkers(), "maxSlotsPerWorker", binding.maxSlotsPerWorker(),
                    "registrationTimeoutMs", binding.registrationTimeoutMs(),
                    "capabilities", binding.capabilities(), "testSandbox", binding.testSandbox());
        }));
        router.post(pool + "/validate").handler(ctx -> http.respond(ctx, 200, () -> validate(ctx)));
        router.post("/api/v1/provisioning/validate").handler(ctx -> http.respond(ctx, 200, () -> validate(ctx)));
        router.put(pool).handler(ctx -> http.respond(ctx, 200, () -> {
            var binding = RequestJson.parse(ctx.body().asString(), Binding.class);
            Configuration validated = configuration(coordinator.providers, binding,
                    declaredCapabilities(ctx, binding));
            return coordinator.configurePool(ctx.pathParam("poolId"), binding.expectedRevision(), validated);
        }));
    }

    private Object validate(RoutingContext ctx) {
        if (http.identity(ctx).machine()) throw new JdbcBrowserSessionStore.Forbidden();
        var binding = RequestJson.parse(ctx.body().asString(), Binding.class);
        binding.slotLimit();
        var provider = coordinator.providers.require(binding.providerId());
        var declared = declaredCapabilities(ctx, binding);
        validatePoolCapabilities(declared, binding.testSandbox());
        var audit = coordinator.store().provisioningAudit();
        String operation = audit.beginValidation(ctx.pathParam("poolId"), http.identity(ctx).owner(), now());
        var report = provider.checkConfiguration(binding.settings());
        audit.validation(operation, report, now());
        return "true".equals(ctx.request().getParam("details")) ? report : report.errors();
    }

    /**
     * The capabilities a save would store: the binding's own, else the pool's current ones (none for a draft).
     * An unknown pool is rejected here the way the save rejects it.
     */
    private Map<String, String> declaredCapabilities(RoutingContext ctx, Binding binding) {
        String poolId = ctx.pathParam("poolId");
        var current = poolId == null ? Map.<String, String>of() : coordinator.poolCapabilities(poolId);
        if (current == null) throw new IllegalArgumentException("Unknown worker pool: " + poolId);
        return binding.capabilities() != null ? binding.capabilities() : current;
    }

    static void validatePoolCapabilities(Map<String, String> declared, TestSandbox sandbox) {
        for (String key : declared.keySet()) {
            if (CapabilityMatcher.isWorkerReported(key)) {
                throw new IllegalArgumentException("jdk and citrus.workspace.* are reported by the worker image; remove " + key);
            }
        }
        String docker = declared.get("docker");
        if (docker != null && !sandbox.dockerEnabled()) {
            throw new IllegalArgumentException("Turn on Docker for tests to declare docker");
        }
        if (docker == null && sandbox.dockerEnabled()) {
            throw new IllegalArgumentException("Declare docker when Docker for tests is on");
        }
        if (docker != null && !"true".equals(docker)) {
            throw new IllegalArgumentException("docker must be true");
        }
        String memory = declared.get("memoryMb");
        if (memory != null) {
            try {
                if (Long.parseLong(memory) > sandbox.memoryMb()) {
                    throw new IllegalArgumentException("memoryMb=" + memory + " exceeds the test sandbox memory ("
                            + sandbox.memoryMb() + " MB)");
                }
            } catch (NumberFormatException notNumeric) {
                throw new IllegalArgumentException("memoryMb must be a whole number of megabytes");
            }
        }
        CapabilityMatcher.validateCapabilities(declared);
    }

    static Configuration configuration(WorkerProvisionerRegistry providers, Binding binding,
                                       Map<String, String> capabilities) {
        int slots = binding.slotLimit();
        var provider = providers.require(binding.providerId());
        var descriptor = provider.descriptor();
        var declared = capabilities == null ? Map.<String, String>of() : capabilities;
        validatePoolCapabilities(declared, binding.testSandbox());
        var errors = provider.validate(binding.settings());
        if (!errors.isEmpty()) throw new IllegalArgumentException("Invalid provider settings: " + errors);
        var settings = new HashMap<>(provider.snapshot(binding.settings()));
        settings.put("maxSlotsPerWorker", Integer.toString(slots));
        return new Configuration(descriptor.id(), declared, settings, binding.maxConcurrentWorkers(),
                binding.registrationTimeoutMs() == null ? 600_000 : binding.registrationTimeoutMs(), binding.testSandbox());
    }

    private long now() {
        return config.clock().getAsLong();
    }
}
