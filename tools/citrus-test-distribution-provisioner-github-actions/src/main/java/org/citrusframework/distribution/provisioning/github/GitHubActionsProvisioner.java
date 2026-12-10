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

package org.citrusframework.distribution.provisioning.github;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.citrusframework.distribution.provisioning.ProviderDescriptor;
import org.citrusframework.distribution.provisioning.WorkerProvisioner;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.citrusframework.distribution.provisioning.WorkerReservation.Lookup;
import org.citrusframework.distribution.provisioning.WorkerReservation.Result;
import org.citrusframework.distribution.provisioning.WorkerReservation.State;
import tools.jackson.databind.JsonNode;

/** One workflow_dispatch per reservation. Missing runs never establish termination. */
public final class GitHubActionsProvisioner implements WorkerProvisioner {
    private final GitHubActionsClient api;
    private final GitHubAppCredentialResolver credentials;
    private final GitHubWorkerIdentityVerifier identity = new GitHubWorkerIdentityVerifier();

    public GitHubActionsProvisioner() {
        this(URI.create("https://api.github.com"), System.getenv("CITRUS_DIST_GITHUB_APP_CATALOGUE"));
    }

    GitHubActionsProvisioner(URI apiOrigin, String catalogue) {
        api = new GitHubActionsClient(apiOrigin);
        credentials = new GitHubAppCredentialResolver(catalogue == null ? null : Path.of(catalogue), api);
    }

    private static ProviderDescriptor.Field field(String key, String label, String pattern, String value, String help) {
        return new ProviderDescriptor.Field(key, label, key.equals("credentialRef") ? "credential-reference" : "text",
                !key.equals("registrationKeyId"), List.of(), Map.of("pattern", pattern), value, help);
    }

    private static final Map<String, String> LINUX_JDK21_CAPABILITIES = Map.of(
            "os", "linux", "jdk", "21", "citrus.workspace.v1", "true", "citrus.workspace.quarkus.v1", "true",
            "citrus.workspace.jvm-layout.v1", "true", "citrus.workspace.jvm-options.v1", "true");

    private static final ProviderDescriptor DESCRIPTOR = new ProviderDescriptor("github-actions", "GitHub Actions", 1, null,
            List.of(field("repository", "Repository", "[A-Za-z0-9_-]+/[A-Za-z0-9_.-]+", null, "Trusted workflow repository (owner/name)."),
                    field("workflow", "Workflow", "[A-Za-z0-9_-][A-Za-z0-9_.-]*\\.ya?ml", "ctd-worker.yml", "Workflow filename."),
                    field("ref", "Allowed ref", "[A-Za-z0-9_-][A-Za-z0-9_./-]*", "main", "Protected branch containing the reviewed workflow."),
                    field("credentialRef", "Credential reference", "[A-Za-z0-9_-]{1,80}", null, "Alias in the coordinator credential catalogue."),
                    field("registrationKeyId", "Registration key ID", "[A-Za-z0-9_-]+", null, "Configure after issuing the pool key.")),
            Map.of("linux-jdk21", new ProviderDescriptor.RunnerProfile(2, LINUX_JDK21_CAPABILITIES),
                    "linux-jdk21-docker", new ProviderDescriptor.RunnerProfile(1, dockerCapabilities())));

    private static Map<String, String> dockerCapabilities() {
        var capabilities = new HashMap<>(LINUX_JDK21_CAPABILITIES);
        capabilities.put("docker", "true");
        return capabilities;
    }

    @Override public ProviderDescriptor descriptor() { return DESCRIPTOR; }

    private static List<ProviderDescriptor.ValidationError> fields(Map<String, String> settings) {
        return DESCRIPTOR.fields().stream().filter(f -> {
            String v = settings.getOrDefault(f.key(), "");
            return (f.required() || !v.isEmpty()) && (v.length() > 255 || !v.matches(f.constraints().get("pattern"))
                    || v.contains("..") || v.endsWith("/") || v.contains("//") || v.endsWith("/."));
        }).map(f -> new ProviderDescriptor.ValidationError(f.key(), "Enter a valid " + f.label().toLowerCase(java.util.Locale.ROOT)))
                .toList();
    }

    @Override public List<ProviderDescriptor.ValidationError> validate(Map<String, String> settings) {
        return checkConfiguration(settings).errors();
    }

    @Override public ValidationReport checkConfiguration(Map<String, String> settings) {
        var errors = fields(settings);
        if (!errors.isEmpty()) return new ValidationReport(errors, List.of());
        var steps = new java.util.LinkedHashMap<CheckStage, CheckOutcome>();
        java.util.function.Consumer<CheckStage> start = stage -> steps.put(stage, CheckOutcome.PASSED);
        try {
            var access = credentials.resolve(settings, start);
            start.accept(CheckStage.EXECUTION_DEFINITION);
            var wf = api.call("GET", workflow(settings), access.token(), null).require(200);
            if (!(".github/workflows/" + settings.get("workflow")).equals(wf.path("path").asString(""))
                    || !"active".equals(wf.path("state").asString(""))) {
                steps.put(CheckStage.EXECUTION_DEFINITION, CheckOutcome.FAILED);
                errors = List.of(new ProviderDescriptor.ValidationError("workflow", "Cannot confirm an active workflow at this path"));
            }
        } catch (GitHubAppCredentialResolver.GrantError denied) {
            steps.put(CheckStage.EXECUTION_PERMISSION, denied.getMessage().contains("unverified") ? CheckOutcome.UNVERIFIED : CheckOutcome.FAILED);
            errors = List.of(new ProviderDescriptor.ValidationError("credentialRef", denied.getMessage()));
        } catch (IOException | RuntimeException e) {
            var stage = steps.lastEntry().getKey();
            steps.put(stage, CheckOutcome.UNVERIFIED);
            String field = switch (stage) {
                case DESTINATION -> "repository";
                case EXECUTION_DEFINITION -> "workflow";
                default -> "credentialRef";
            };
            errors = List.of(new ProviderDescriptor.ValidationError(field, "Access could not be verified"));
        }
        for (var stage : CheckStage.values()) steps.putIfAbsent(stage, CheckOutcome.SKIPPED);
        return new ValidationReport(errors, steps.entrySet().stream().map(e -> new Check(e.getKey(), e.getValue())).toList());
    }

    @Override public Map<String, String> snapshot(Map<String, String> settings) {
        try {
            var result = new HashMap<String, String>();
            for (var field : DESCRIPTOR.fields()) {
                if (settings.containsKey(field.key())) result.put(field.key(), settings.get(field.key()));
            }
            result.put("repositoryId", Long.toString(credentials.resolve(settings).repositoryId()));
            return Map.copyOf(result);
        } catch (IOException e) {
            throw new IllegalArgumentException("Repository identity unverified");
        }
    }

    @Override public boolean requiresPoolRegistrationKey() { return true; }

    @Override public Result request(WorkerReservation reservation) {
        var settings = reservation.settings();
        if (!fields(settings).isEmpty() || settings.getOrDefault("registrationKeyId", "").isBlank()
                || !settings.containsKey("repositoryId")) return result(State.ABSENT, null, "Incomplete dispatch binding");
        GitHubAppCredentialResolver.Access access;
        try {
            access = credentials.resolve(settings);
        } catch (GitHubActionsClient.RetryableFailure retry) {
            return new Result(State.UNKNOWN, null, "Retry credential lookup before dispatch", Instant.now(),
                    WorkerReservation.Diagnostic.RETRY_BEFORE_DISPATCH);
        } catch (IOException | RuntimeException e) {
            return new Result(State.ABSENT, null, "Credential unavailable before dispatch", Instant.now(), WorkerReservation.Diagnostic.ACCESS_DENIED);
        }
        try {
            var inputs = new HashMap<>(Map.of("reservation", reservation.reservationId(), "pool", reservation.poolId()));
            if ("true".equals(settings.get("dockerEnabled"))) {
                inputs.put("docker_enabled", "true");
            }
            var response = api.call("POST", workflow(settings) + "/dispatches", access.token(), Map.of("ref", settings.get("ref"),
                    "inputs", inputs));
            if (response.status() == 200 || response.status() == 204) {
                long id = response.body().path("workflow_run_id").asLong(0);
                return result(State.QUEUED, id > 0 ? Long.toString(id) : null, "Dispatch accepted");
            }
            if (response.throttled()) {
                return new Result(State.UNKNOWN, null, "Dispatch rate limited", Instant.now(),
                        WorkerReservation.Diagnostic.RETRY_BEFORE_DISPATCH);
            }
            if (List.of(400, 401, 403, 404, 422).contains(response.status())) {
                return new Result(State.ABSENT, null, "Dispatch rejected (HTTP " + response.status() + ")", Instant.now(),
                        WorkerReservation.Diagnostic.DISPATCH_REJECTED);
            }
        } catch (GitHubActionsClient.RetryWindowActive beforeSend) {
            return new Result(State.UNKNOWN, null, "Retry window active before dispatch", Instant.now(),
                    WorkerReservation.Diagnostic.RETRY_BEFORE_DISPATCH);
        } catch (IOException | RuntimeException uncertain) {
            // The request may already have reached the workflow.
        }
        return result(State.UNKNOWN, null, "Dispatch outcome unknown");
    }

    @Override public Result lookup(Lookup lookup) { return observe(lookup, false); }
    @Override public Result release(Lookup lookup) { return observe(lookup, true); }

    private Result observe(Lookup lookup, boolean cancel) {
        var reservation = lookup.reservation();
        var settings = reservation.settings();
        String handle = lookup.handle();
        try {
            if (!fields(settings).isEmpty() || !settings.containsKey("repositoryId")) return result(State.UNKNOWN, handle, "Invalid saved binding");
            var access = credentials.observe(settings, cancel);
            String token = access.token();
            String runs = "/repos/" + settings.get("repository") + "/actions/runs/";
            if (handle == null) {
                long start = lookup.dispatchClaimedAt() == null ? 0 : lookup.dispatchClaimedAt().minusSeconds(60).getEpochSecond();
                handle = findRun(settings, token, reservation, start, Instant.now().plusSeconds(60).getEpochSecond(), 0);
            }
            if (handle == null || !handle.matches("[1-9][0-9]*")) return result(State.UNKNOWN, lookup.handle(), "Run not located");
            var run = api.call("GET", runs + handle, token, null).require(200);
            if (!matches(run, reservation) || !handle.equals(run.path("id").asString(""))) {
                return new Result(State.UNKNOWN, lookup.handle(), "Run identity mismatch", Instant.now(), WorkerReservation.Diagnostic.IDENTITY_UNVERIFIED);
            }
            State state = switch (run.path("status").asString("")) {
                case "completed" -> State.TERMINAL;
                case "in_progress" -> State.ACTIVE;
                case "queued", "pending", "waiting", "requested" -> State.QUEUED;
                default -> State.UNKNOWN;
            };
            if (cancel && access.canCancel() && state != State.TERMINAL) {
                try {
                    api.call("POST", runs + handle + "/cancel", token, null).require(202);
                } catch (IOException | RuntimeException failure) {
                    return result(state, handle, "Cancellation unconfirmed");
                }
                return new Result(state, handle, "Cancellation accepted", Instant.now(), WorkerReservation.Diagnostic.CANCELLATION_ACCEPTED);
            }
            return result(state, handle, "Workflow " + state.name().toLowerCase(java.util.Locale.ROOT));
        } catch (GitHubAppCredentialResolver.GrantError denied) {
            return new Result(State.UNKNOWN, lookup.handle(), "Original Actions grant unavailable", Instant.now(), WorkerReservation.Diagnostic.ACCESS_DENIED);
        } catch (IOException | RuntimeException e) {
            return result(State.UNKNOWN, lookup.handle(), "Cannot verify workflow run or credential access");
        }
    }

    private String findRun(Map<String, String> settings, String token, WorkerReservation reservation,
                           long start, long end, int depth) throws IOException {
        String query = workflow(settings) + "/runs?event=workflow_dispatch&branch=" + settings.get("ref");
        if (start > 0) query += "&created=" + Instant.ofEpochSecond(start) + ".." + Instant.ofEpochSecond(end);
        String handle = null;
        for (int page = 1; page <= 10; page++) {
            var entries = api.call("GET", query + "&per_page=100&page=" + page, token, null).require(200).path("workflow_runs");
            for (var run : entries) {
                if (matches(run, reservation)) {
                    if (handle != null) throw new IOException("Ambiguous run correlation");
                    handle = run.path("id").asString("");
                }
            }
            if (entries.size() < 100) return handle;
        }
        if (start <= 0 || start >= end || depth >= 4) throw new IOException("Run correlation search incomplete");
        long middle = start + (end - start) / 2;
        String earlier = findRun(settings, token, reservation, start, middle, depth + 1);
        String later = findRun(settings, token, reservation, middle + 1, end, depth + 1);
        if (earlier != null && later != null) throw new IOException("Ambiguous run correlation");
        return earlier == null ? later : earlier;
    }

    private static boolean matches(JsonNode run, WorkerReservation r) {
        String workflow = ".github/workflows/" + r.settings().get("workflow");
        String path = run.path("path").asString("");
        return ("CTD worker " + r.reservationId()).equals(run.path("display_title").asString(""))
                && "workflow_dispatch".equals(run.path("event").asString(""))
                && r.settings().get("ref").equals(run.path("head_branch").asString(""))
                && (workflow.equals(path) || (workflow + "@" + r.settings().get("ref")).equals(path))
                && r.settings().get("repositoryId").equals(run.path("repository").path("id").asString(""));
    }

    @Override public Optional<Identity> verifyIdentity(Lookup lookup, String assertion) {
        return identity.verify(lookup, assertion);
    }

    private static String workflow(Map<String, String> settings) {
        return "/repos/" + settings.get("repository") + "/actions/workflows/" + settings.get("workflow");
    }

    private static Result result(State state, String handle, String message) {
        return new Result(state, handle, message, Instant.now());
    }
}
