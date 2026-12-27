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

package org.citrusframework.distribution.junit;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.citrusframework.distribution.cache.BlobCacheDirectory;
import org.citrusframework.distribution.cache.ClasspathPackager;
import org.citrusframework.distribution.cache.WorkspacePackager;
import org.citrusframework.distribution.config.PathRewriter;
import org.citrusframework.distribution.config.TransferRetry;
import org.citrusframework.distribution.config.DistributionJson;
import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.ForkedJvmOptions;
import org.citrusframework.distribution.config.JacocoAgent;
import org.citrusframework.distribution.config.QuarkusWorkspace;
import org.citrusframework.distribution.logs.TestLogReader;
import org.citrusframework.distribution.model.ArtifactRef;
import org.citrusframework.distribution.model.CoordinatorEvent;
import org.citrusframework.distribution.model.BuildSessionResponse;
import org.citrusframework.distribution.model.CompleteSessionRequest;
import org.citrusframework.distribution.model.CreateSessionRequest;
import org.citrusframework.distribution.model.PartitionPolicy;
import org.citrusframework.distribution.model.SubmitWorkRequest;
import org.citrusframework.distribution.model.SubmitWorkResponse;
import org.citrusframework.distribution.model.TestOutputState;
import org.citrusframework.distribution.model.WorkUnitSpec;
import org.citrusframework.distribution.workspace.IsolatedTestLock;
import org.citrusframework.distribution.model.WorkerTestEventPayload;
import org.citrusframework.distribution.model.WorkspaceFileSet;
import org.citrusframework.distribution.workspace.WorkspaceLease;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryListener;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.LauncherExecutionRequest;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestPlan;

import tools.jackson.core.type.TypeReference;

/**
 * Decorating JUnit Platform {@link Launcher} that partitions discovered tests across Citrus Test Distribution
 * workers while replaying results into local IDE/Surefire {@link TestExecutionListener}s.
 */
public class DistributedLauncher implements Launcher {

    private static final System.Logger LOG = System.getLogger(DistributedLauncher.class.getName());
    // Exact class names whose class-level local pin the build explicitly overrides.
    private static final String REMOTE_LOCAL_ONLY_CLASSES_PROPERTY = "citrus.test.distribution.remoteLocalOnlyClasses";
    // Fully qualified Class#method selectors for overriding individual method-level pins.
    private static final String REMOTE_LOCAL_ONLY_METHODS_PROPERTY = "citrus.test.distribution.remoteLocalOnlyMethods";

    // Host-resolved runtime jars or directories, transferred in addition to the test JVM's classpath.
    private static final String ADDITIONAL_WORKER_CLASSPATH_PROPERTY = "citrus.test.distribution.additionalWorkerClasspath";

    private final Launcher delegate;
    private final List<TestExecutionListener> registeredListeners = new CopyOnWriteArrayList<>();

    public DistributedLauncher(Launcher delegate) {
        this.delegate = delegate;
    }

    @Override
    public void registerLauncherDiscoveryListeners(LauncherDiscoveryListener... listeners) {
        delegate.registerLauncherDiscoveryListeners(listeners);
    }

    @Override
    public void registerTestExecutionListeners(TestExecutionListener... listeners) {
        // Kept here, not on the delegate: results reach them through this launcher exactly once, whether a test ran
        // locally through the delegate (passed per call) or remotely (replayed).
        if (listeners != null) {
            registeredListeners.addAll(List.of(listeners));
        }
    }

    @Override
    public TestPlan discover(LauncherDiscoveryRequest discoveryRequest) {
        return delegate.discover(discoveryRequest);
    }

    @Override
    public void execute(LauncherDiscoveryRequest discoveryRequest, TestExecutionListener... listeners) {
        TestPlan plan = delegate.discover(discoveryRequest);
        executeDistributed(plan, listeners);
    }

    @Override
    public void execute(TestPlan testPlan, TestExecutionListener... listeners) {
        executeDistributed(testPlan, listeners);
    }

    @Override
    public void execute(LauncherExecutionRequest executionRequest) {
        TestPlan plan = executionRequest.getTestPlan()
                .orElseGet(() -> delegate.discover(executionRequest.getDiscoveryRequest()
                        .orElseThrow(() -> new IllegalArgumentException("Missing TestPlan and DiscoveryRequest"))));
        TestExecutionListener[] extra = executionRequest.getAdditionalTestExecutionListeners()
                .toArray(new TestExecutionListener[0]);
        executeDistributed(plan, extra);
    }

    private void executeDistributed(TestPlan testPlan, TestExecutionListener[] callListeners) {
        // Only requests explicitly marked as embedded can use a local execution on another thread.
        if (DistributionLauncherInterceptor.isInLocalScope()
                || (DistributionLauncherInterceptor.isExecutingLocally() && testPlan.getConfigurationParameters()
                        .getBoolean(DistributionLauncherInterceptor.EMBEDDED_LAUNCHER_PARAMETER).orElse(false))) {
            executeDelegateLocally(testPlan, callListeners);
            return;
        }

        JacksonClasspathCheck.conflicts(Thread.currentThread().getContextClassLoader())
                .forEach(conflict -> LOG.log(System.Logger.Level.WARNING, "Citrus Test Distribution: {0}", conflict));
        DiscoveredWorkExtractor.ExtractedWork extractedWork = DiscoveredWorkExtractor.extract(
                testPlan, DistributionSettings.getDefaultTestDurationMs(),
                DiscoveredWorkExtractor.partiallySelectedClasses(delegate, testPlan),
                configuredSelectors(REMOTE_LOCAL_ONLY_CLASSES_PROPERTY),
                configuredSelectors(REMOTE_LOCAL_ONLY_METHODS_PROPERTY));
        Map<String, String> moduleRequirements = DistributionSettings.parseRequires(
                WorkspaceSettings.setting(DistributionSettings.REQUIRES_PROPERTY, DistributionSettings.REQUIRES_ENV));
        DiscoveredWorkExtractor.ExtractedWork discovered = moduleRequirements.isEmpty() ? extractedWork
                : requireModuleCapabilities(extractedWork, moduleRequirements);

        if (discovered.remoteUnits().isEmpty() && discovered.localUnits().isEmpty()) {
            executeDelegateLocally(testPlan, callListeners);
            return;
        }

        String externalSessionId = System.getProperty(DistributionSettings.SESSION_ID_PROPERTY);
        boolean ownsSession = externalSessionId == null || externalSessionId.isBlank();
        String moduleName = System.getProperty(DistributionSettings.MODULE_NAME_PROPERTY, "default");
        String execution = System.getProperty(DistributionSettings.MAVEN_TEST_EXECUTION_PROPERTY);
        // Without a shared session every launch reports to its own one, so there is no earlier result to repeat.
        TestLaunches launches = ownsSession ? new TestLaunches() : TestLaunches.of(externalSessionId, moduleName, execution);
        List<WorkUnitSpec> launched = new ArrayList<>(discovered.localUnits());
        launched.addAll(discovered.remoteUnits());
        int rerun = launches.start(launched);

        String selectedPool = System.getProperty(DistributionSettings.POOL_ID_PROPERTY);
        boolean managed = selectedPool != null && !selectedPool.isBlank();
        if (discovered.remoteUnits().isEmpty()) {
            var localClient = new CoordinatorHttpClient(DistributionSettings.getCoordinatorUrl(),
                    DistributionSettings.ciClientId(), DistributionSettings.ciClientSecret(), DistributionSettings.getConnectTimeoutMs());
            if (managed) {
                try {
                    localClient.useForkOwner();
                } catch (IOException | IllegalArgumentException e) {
                    LOG.log(System.Logger.Level.WARNING, "Owner credentials unavailable for local result delivery", e);
                }
            }
            var delivery = new LocalResultDelivery(localClient, externalSessionId, "local-host", rerun);
            delivery.flush();
            LocalFallbackExecutor.executeLocally(delegate, discovered.localUnits(),
                    combineListeners(callListeners).toArray(TestExecutionListener[]::new), delivery);
            delivery.flush();
            return;
        }

        // Inputs are packaged before the coordinator is contacted, so a missing required input fails fast.
        WorkspaceSettings workspace = WorkspaceSettings.resolve();
        List<String> testJvmOptions = ForkedJvmOptions.capture();

        String coordinatorUrl = DistributionSettings.getCoordinatorUrl();
        boolean fallbackLocal = !managed && DistributionSettings.isFallbackLocal();

        CoordinatorHttpClient client = new CoordinatorHttpClient(
                coordinatorUrl, DistributionSettings.ciClientId(), DistributionSettings.ciClientSecret(), DistributionSettings.getConnectTimeoutMs());

        if (managed) configureManagedClient(client, externalSessionId, selectedPool);
        Path rootName = workspace.hostBaseDir().getFileName();
        String configuredProjectName = System.getProperty(DistributionSettings.PROJECT_NAME_PROPERTY);
        String projectName = configuredProjectName == null || configuredProjectName.isBlank()
                ? (rootName == null ? "junit-project" : rootName.toString()) : configuredProjectName;
        String projectKey = System.getProperty(DistributionSettings.PROJECT_KEY_PROPERTY);
        if ((projectKey == null || projectKey.isBlank()) && configuredProjectName == null) {
            projectKey = "workspace:" + ClasspathPackager.sha256Hex(
                    workspace.hostBaseDir().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        String submission = submissionId(ownsSession ? null : externalSessionId, moduleName, discovered.remoteUnits(), rerun);
        String scope = DistributionSettings.historyScope(projectKey, projectName);
        Supplier<Set<String>> chooseLocal = () -> launches.localKeys(rerun, discovered.remoteUnits(),
                () -> durationLocalKeys(discovered, workspace, client, scope, managed));
        Set<String> localKeys = !ownsSession && execution != null && !execution.isBlank()
                ? LocalResultDelivery.rememberPlacement(client, externalSessionId, submission, chooseLocal)
                : chooseLocal.get();
        launches.placed(discovered.remoteUnits(), localKeys);
        List<WorkUnitSpec> local = new ArrayList<>(discovered.localUnits());
        List<WorkUnitSpec> remote = new ArrayList<>();
        for (WorkUnitSpec unit : discovered.remoteUnits()) {
            (localKeys.contains(unit.key()) ? local : remote).add(unit);
        }
        var extracted = new DiscoveredWorkExtractor.ExtractedWork(local, remote, discovered.hasRemoteOnlyUnits(),
                discovered.durationEligibleKeys());
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Citrus Test Distribution interrupted before test execution");
        }
        if (extracted.remoteUnits().isEmpty()) {
            var delivery = new LocalResultDelivery(client, externalSessionId, "local-host", rerun);
            delivery.flush();
            LocalFallbackExecutor.executeTestPlanLocally(delegate, testPlan, extracted.localUnits(),
                    combineListeners(callListeners).toArray(TestExecutionListener[]::new), delivery);
            delivery.flush();
            return;
        }

        String sessionId = externalSessionId;
        try {
            if (ownsSession) {
                BuildSessionResponse created = client.createSession(new CreateSessionRequest(
                        projectName,
                        "local",
                        "HEAD",
                        List.of(),
                        DistributionSettings.findConfiguredMaxPartitionSize().orElse(0),
                        DistributionSettings.getMaxRetries(), List.of(), projectKey,
                        System.getProperty(DistributionSettings.RUN_GROUP_PROPERTY)));
                sessionId = created.sessionId();
            }
        } catch (ProtocolMismatchException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } catch (Exception e) {
            if (extracted.hasRemoteOnlyUnits() || !fallbackLocal) {
                throw new IllegalStateException(
                        "Citrus Test Distribution coordinator unreachable at " + coordinatorUrl
                                + " and remote execution is required", e);
            }
            LOG.log(System.Logger.Level.WARNING, "Coordinator {0} unreachable ({1}); falling back to local execution", coordinatorUrl, e.getMessage());
            List<WorkUnitSpec> all = new ArrayList<>(extracted.localUnits());
            all.addAll(extracted.remoteUnits());
            TestExecutionListener[] listeners = combineListeners(callListeners).toArray(TestExecutionListener[]::new);
            if (all.stream().anyMatch(WorkUnitSpec::sharded)) {
                LocalFallbackExecutor.executeShares(delegate, testPlan, all, listeners, result -> { });
            } else {
                LocalFallbackExecutor.executeLocally(delegate, all, listeners);
            }
            return;
        }

        List<TestExecutionListener> allListeners = combineListeners(callListeners);
        SurefireReportWriter reportWriter = new SurefireReportWriter();

        LocalFallbackExecutor.LocalExecutionStats localStats = new LocalFallbackExecutor.LocalExecutionStats(0, 0, 0, 0L);

        boolean sessionCompleted = false;
        LocalFallbackExecutor.LocalExecutionStats lostStats =
                new LocalFallbackExecutor.LocalExecutionStats(0, 0, 0, 0L);

        try {
            // Only now: tests that all run on this host, by selection or as fallback, need no coverage from workers.
            WorkerCoverage coverage = WorkerCoverage.of(ManagementFactory.getRuntimeMXBean().getInputArguments(),
                    DistributionSettings.isCoverageRequired()).orElse(null);
            Map<Path, String> mavenOutputs = mavenOutputDirectories();
            TestJvmClasspath launchClasspath = TestJvmClasspath.capture(
                    Stream.concat(workspace.additionalClasspath().stream(), olderJUnitLauncher().stream()).toList());
            Map<String, String> properties = PathRewriter.rewriteHostProperties(
                    collectPropagatedProperties(), workspace.hostBaseDir(), workspace.hostBuildDir(),
                    workspace.externalBuildDirectory());
            // The host filter drops every citrus.test.distribution.* key; workers still need the capture mode.
            properties.put(DistributionSettings.OUTPUT_CAPTURE_PROPERTY, DistributionSettings.getOutputCaptureMode().name());
            if (!testJvmOptions.isEmpty()) {
                properties.put(ForkedJvmOptions.PROPERTY, DistributionJson.toJson(testJvmOptions));
            }
            ForkedJvmOptions.Layout jvmLayout = workspace.jvmLayout(launchClasspath);
            if (jvmLayout != null) {
                properties.put(ForkedJvmOptions.LAYOUT_PROPERTY, DistributionJson.toJson(jvmLayout));
            }
            String defaultAssertions = System.getProperty(ForkedJvmOptions.ASSERTIONS_PROPERTY);
            if (defaultAssertions == null && System.getProperty("surefire.test.class.path") != null) {
                defaultAssertions = "true";
            }
            if (defaultAssertions != null) {
                properties.put(ForkedJvmOptions.ASSERTIONS_PROPERTY, defaultAssertions);
            }
            if (coverage != null) {
                properties.put(JacocoAgent.OPTIONS_PROPERTY, coverage.options());
            }
            String activeSessionId = sessionId;

            List<WorkUnitSpec> lostUnits = new ArrayList<>();
            PartitionOutcomes outcomes = new PartitionOutcomes(new HostOutputCommitter(workspace.hostBaseDir(), workspace.hostBuildDir(),
                    workspace.outputPaths(), workspace.cacheExclusion()), workspace.cache(), coverage);
            Map<String, WorkUnitSpec> unitsByKey = new LinkedHashMap<>();
            extracted.remoteUnits().forEach(unit -> unitsByKey.putIfAbsent(unit.key(), unit));
            List<WorkUnitSpec> expectedUnits = new ArrayList<>(extracted.localUnits());
            expectedUnits.addAll(extracted.remoteUnits());
            RemoteResultReplayer replayer = new RemoteResultReplayer(testPlan, allListeners, expectedUnits);
            // Partition logs stay open until the reports are written, only when a report directory is configured.
            String reportDirProp = System.getProperty(DistributionSettings.REPORT_DIR_PROPERTY);
            List<DownloadedTestLogs> retainedLogs = reportDirProp != null && !reportDirProp.isBlank()
                    ? new ArrayList<>() : null;
            try {
                notifyTestPlanExecutionStarted(allListeners, testPlan);
                Throwable executionFailure = null;
                try {
                    // Exactly one side can claim this permit: the worker POST or cancellation after local failure.
                    AtomicBoolean maySubmit = new AtomicBoolean(true);
                    Callable<SubmitWorkResponse> remoteSubmission = () -> prepareAndSubmit(
                            client, activeSessionId, submission, rerun, moduleName, managed, workspace, testJvmOptions, coverage,
                            launchClasspath, jvmLayout, mavenOutputs, properties, extracted.remoteUnits(), maySubmit);
                    SubmitWorkResponse submitted;
                    if (extracted.localUnits().isEmpty()) {
                        submitted = remoteSubmission.call();
                    } else {
                        // Keep JUnit and its listeners on the caller thread while the worker request is prepared.
                        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                            Future<SubmitWorkResponse> submissionTask = executor.submit(remoteSubmission);
                            try {
                                var localDelivery = new LocalResultDelivery(client, sessionId, "local-host", rerun);
                                localStats = LocalFallbackExecutor.executeLocally(delegate, extracted.localUnits(),
                                        new TestExecutionListener[] {replayer.liveListener()}, localDelivery);
                                if (retainedLogs != null) localStats.executions().forEach(reportWriter::record);
                                replayer.localUnitsDone(keysOf(extracted.localUnits()));
                                localDelivery.flush();
                            } catch (RuntimeException | Error localFailure) {
                                // The coordinator may already have committed this request, even before its HTTP
                                // response arrives. Keep ownership of the submission through its terminal events.
                                if (maySubmit.compareAndSet(true, false)) {
                                    submissionTask.cancel(true);
                                } else {
                                    drainAfterLocalFailure(client, sessionId, selectedPool, submission, submissionTask, localFailure);
                                }
                                throw localFailure;
                            }
                            submitted = awaitSubmission(submissionTask);
                        }
                    }
                    Set<String> submittedPartitions = Set.copyOf(submitted.partitionIds());
                    Set<String> pendingPartitions = new HashSet<>(submitted.partitionIds());
                    streamPartitions(client, activeSessionId, selectedPool, submitted,
                            event -> handleCoordinatorEvent(event, replayer, reportWriter, submittedPartitions,
                                    pendingPartitions, lostUnits, unitsByKey, outcomes, client, activeSessionId, retainedLogs));
                    if (!lostUnits.isEmpty()) {
                        if (!fallbackLocal || extracted.hasRemoteOnlyUnits()) {
                            throw new IllegalStateException("Remote partitions were lost: " + lostUnits.size());
                        }
                        LOG.log(System.Logger.Level.WARNING, "Executing {0} lost remote work unit(s) locally", lostUnits.size());
                        var fallbackDelivery = new LocalResultDelivery(client, sessionId, "local-fallback", rerun);
                        fallbackDelivery.flush();
                        lostStats = LocalFallbackExecutor.executeLocally(delegate, lostUnits,
                                new TestExecutionListener[] {replayer.liveListener()}, fallbackDelivery);
                        if (retainedLogs != null) lostStats.executions().forEach(reportWriter::record);
                        replayer.localUnitsDone(keysOf(lostUnits));
                        fallbackDelivery.flush();
                    }
                } catch (Exception | Error failure) {
                    executionFailure = failure;
                    throw failure;
                } finally {
                    replayer.finishStartedContainers();
                    notifyTestPlanExecutionFinished(allListeners, testPlan);
                    if (retainedLogs != null) {
                        try {
                            reportWriter.writeReports(Path.of(reportDirProp));
                        } catch (IOException | RuntimeException reportFailure) {
                            if (executionFailure == null) throw reportFailure;
                            executionFailure.addSuppressed(reportFailure);
                        }
                    }
                }

                RuntimeException outputFailure = outcomes.finish();

                if (ownsSession) {
                    client.completeSession(sessionId, new CompleteSessionRequest(
                            localStats.passed() + lostStats.passed(),
                            localStats.failed() + lostStats.failed(),
                            localStats.skipped() + lostStats.skipped(),
                            localStats.serialDurationMs() + lostStats.serialDurationMs(),
                            outputFailure != null,
                            outputFailure != null ? describe(outputFailure) : null));
                    sessionCompleted = true;
                }
                if (outputFailure != null) {
                    throw outputFailure;
                }
            } finally {
                // Every abort path (lost partitions, stream errors, failures in the event handler) drops staged outputs
                // and the partition logs kept for the reports.
                if (retainedLogs != null) {
                    retainedLogs.forEach(DownloadedTestLogs::close);
                }
                outcomes.committer().discardStaging();
            }
        } catch (RuntimeException | Error re) {
            if (ownsSession && !sessionCompleted) {
                completeOwnedSessionOnFailure(client, sessionId, localStats, lostStats, re);
            }
            throw re;
        } catch (Exception e) {
            if (ownsSession && !sessionCompleted) {
                completeOwnedSessionOnFailure(client, sessionId, localStats, lostStats, e);
            }
            // Surefire sends the top-level message to Maven and keeps the cause chain in its fork dump.
            throw new IllegalStateException(
                    "Distributed test execution failed for session " + sessionId + ": " + describe(e), e);
        }
    }

    private static void configureManagedClient(CoordinatorHttpClient client, String session, String pool) {
        try {
            if (session == null) throw new IOException("A managed pool requires a Maven reactor session");
            client.useForkOwner();
            var placement = client.getPlacement(session);
            if (placement == null || !pool.equals(placement.poolId())) throw new IOException("Coordinator did not acknowledge selected pool");
        } catch (IOException e) {
            throw new IllegalStateException("Cannot confirm strict placement on " + pool, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while confirming worker placement", e);
        }
    }

    private static final class DiscoveryNotice implements AutoCloseable {
        private final CoordinatorHttpClient client;
        private final String session;
        private final String submission;
        private java.util.concurrent.ScheduledExecutorService renewals;

        DiscoveryNotice(CoordinatorHttpClient client, String session, String submission) {
            this.client = client;
            this.session = session;
            this.submission = submission;
        }

        void start(List<WorkUnitSpec> units, boolean independentOutputs) throws IOException, InterruptedException {
            Map<Map<String, String>, Integer> groups = new LinkedHashMap<>();
            units.forEach(unit -> groups.merge(unit.requiredCapabilities(), 1, Integer::sum));
            int size = DistributionSettings.findConfiguredMaxPartitionSize().orElse(1);
            var estimate = new org.citrusframework.distribution.model.WorkerDemandRequest(groups.entrySet().stream()
                    .map(e -> new org.citrusframework.distribution.model.WorkerDemandRequest.Group(e.getKey(),
                            independentOutputs ? Math.ceilDiv(e.getValue(), size) : 1)).toList());
            client.demand(session, submission, estimate);
            renewals = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("ctd-demand-renewal").factory());
            renewals.scheduleWithFixedDelay(() -> {
                try {
                    client.demand(session, submission, estimate);
                } catch (Exception e) {
                    LOG.log(System.Logger.Level.WARNING, "Worker demand renewal failed for {0}", session);
                }
            }, 30, 30, java.util.concurrent.TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            if (renewals != null) renewals.shutdownNow();
            try {
                client.demand(session, submission, null);
            } catch (IOException e) {
                LOG.log(System.Logger.Level.WARNING, "Could not withdraw worker demand for {0}", session);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static SubmitWorkResponse prepareAndSubmit(
            CoordinatorHttpClient client, String sessionId, String submission, int rerun, String moduleName, boolean managed,
            WorkspaceSettings workspace, List<String> testJvmOptions, WorkerCoverage coverage, TestJvmClasspath launchClasspath,
            ForkedJvmOptions.Layout jvmLayout, Map<Path, String> mavenOutputs, Map<String, String> properties,
            List<WorkUnitSpec> selectedUnits, AtomicBoolean maySubmit) throws IOException, InterruptedException {
        PackagedClasspath packaged = packageCurrentClasspath(launchClasspath.artifacts(), mavenOutputs);
        TestJvmClasspath.JavaRelease javaRelease = launchClasspath.javaRelease(testJvmOptions.contains("--enable-preview"));
        Map<String, ClasspathPackager.PackagedArtifact> uploadable = new LinkedHashMap<>(packaged.byDigest());
        List<WorkspaceFileSet> inputs = new ArrayList<>(workspace.inputArtifacts());
        boolean requireFork = jvmLayout != null || !testJvmOptions.isEmpty() || coverage != null;
        boolean requireJvmLayout = requireFork || properties.containsKey(ForkedJvmOptions.ASSERTIONS_PROPERTY);
        List<WorkUnitSpec> remoteUnits = selectedUnits.stream().map(unit -> requireJava(unit, javaRelease, requireJvmLayout)).toList();
        if (workspace.quarkusModel() != null) {
            QuarkusBootstrapInputs quarkus = QuarkusBootstrapInputs.prepare(workspace.quarkusModel(),
                    workspace.hostBaseDir(), workspace.hostBuildDir(), packaged.paths(), mavenOutputs.keySet(),
                    workspace::launcherCache, inputs);
            inputs.addAll(quarkus.inputs());
            properties.put(QuarkusWorkspace.PROPERTY, DistributionJson.toJson(quarkus.layout()));
            remoteUnits = remoteUnits.stream().map(unit -> requireCapabilities(unit, Map.of(QuarkusWorkspace.CAPABILITY, "true"))).toList();
        }
        for (WorkspaceFileSet input : inputs) {
            uploadable.putIfAbsent(input.artifact().sha256(), new ClasspathPackager.PackagedArtifact(
                    input.artifact(), workspace.cache().resolveBlobPath(input.artifact().sha256()), null));
        }
        if (coverage != null) {
            ClasspathPackager.PackagedArtifact agent = coverage.agentJar();
            uploadable.putIfAbsent(agent.ref().sha256(), agent);
            inputs.add(new WorkspaceFileSet(JacocoAgent.JAR_PATH, agent.ref()));
            // An older worker would run the tests without measuring them.
            remoteUnits = remoteUnits.stream().map(unit -> requireCapabilities(unit, Map.of(JacocoAgent.CAPABILITY, "true"))).toList();
        }
        try (var notice = managed ? new DiscoveryNotice(client, sessionId, java.util.UUID.randomUUID().toString()) : null) {
            if (notice != null) notice.start(remoteUnits, workspace.outputPaths().isEmpty());
            List<String> allDigests = List.copyOf(uploadable.keySet());
            List<String> missing = client.findMissingDigests(sessionId, allDigests);
            Set<String> missingSet = new HashSet<>(missing);

            for (String sha : missing) {
                ClasspathPackager.PackagedArtifact artifact = uploadable.get(sha);
                if (artifact != null) {
                    client.uploadArtifact(sessionId, artifact);
                }
            }

            int uploadedCount = missingSet.size();
            int cachedCount = Math.max(0, allDigests.size() - uploadedCount);
            if (!maySubmit.compareAndSet(true, false)) throw new CancellationException("Local launcher failed before worker submission");
            return client.submitWork(sessionId, new SubmitWorkRequest(
                    submission,
                    moduleName,
                    packaged.artifacts(),
                    properties,
                    remoteUnits,
                    cachedCount,
                    uploadedCount,
                    inputs,
                    workspace.outputPaths(),
                    workspace.forkWorkspace() || requireFork || olderJUnitLauncher().isPresent(),
                    workspace.partitionPolicy(),
                    workspace.workingDirectory(), notice == null ? null : notice.submission, rerun));
        }
    }

    private static void streamPartitions(CoordinatorHttpClient client, String sessionId, String pool,
                                         SubmitWorkResponse submitted, Predicate<CoordinatorEvent> completed)
            throws IOException, InterruptedException {
        if (submitted.partitionIds().isEmpty()) return;
        long timeoutMs = DistributionSettings.getSessionTimeoutMs();
        if (pool != null && !pool.isBlank()) {
            timeoutMs = client.awaitWorkerStartup(sessionId, pool, java.util.Objects.requireNonNull(submitted.acceptedAt()), timeoutMs);
        }
        client.streamSubmissionEvents(sessionId, submitted, timeoutMs, completed);
    }

    private static void drainAfterLocalFailure(CoordinatorHttpClient client, String sessionId, String pool, String submissionId,
                                               Future<SubmitWorkResponse> submission, Throwable localFailure) {
        try {
            SubmitWorkResponse receipt = awaitSubmission(submission);
            Set<String> pending = new HashSet<>(receipt.partitionIds());
            streamPartitions(client, sessionId, pool, receipt, event -> {
                if ("session.aborted".equals(event.type()) || "session.completed".equals(event.type())) return true;
                if ("partition.completed".equals(event.type()) || "partition.lost".equals(event.type())) {
                    pending.remove(event.partitionId());
                }
                return pending.isEmpty();
            });
        } catch (Exception | Error cleanupFailure) {
            if (cleanupFailure instanceof InterruptedException) Thread.currentThread().interrupt();
            localFailure.addSuppressed(new IllegalStateException(
                    "Could not drain worker submission " + submissionId + " in session " + sessionId, cleanupFailure));
        }
    }

    private static SubmitWorkResponse awaitSubmission(Future<SubmitWorkResponse> submission) throws Exception {
        try {
            return submission.get();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw (Error) failure.getCause();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        }
    }

    private void executeDelegateLocally(TestPlan testPlan, TestExecutionListener[] callListeners) {
        var listeners = combineListeners(callListeners).toArray(TestExecutionListener[]::new);
        DistributionLauncherInterceptor.runLocally(listeners, scoped -> delegate.execute(testPlan, scoped));
    }

    private static Set<String> durationLocalKeys(
            DiscoveredWorkExtractor.ExtractedWork work, WorkspaceSettings workspace, CoordinatorHttpClient client,
            String historyScope, boolean managed) {
        // An explicit worker fork is compatible with local execution inside Maven's own test fork.
        // Worker-only classpaths and private workspace inputs/outputs still require the worker path.
        if (workspace.requiresWorkerWorkspace()
                || (workspace.explicitFork() && System.getProperty("surefire.real.class.path") == null)) {
            return Set.of();
        }
        long threshold = DistributionSettings.getMinRemoteDurationMs();
        boolean allowColdPlacement = !managed && !workspace.forkWorkspace() && !work.hasRemoteOnlyUnits()
                && work.remoteUnits().size() <= DistributionSettings.getMinRemoteColdUnits()
                && work.remoteUnits().stream().allMatch(unit -> unit.requiredCapabilities().isEmpty());
        List<String> lookupKeys = allowColdPlacement ? keysOf(work.remoteUnits()) : List.copyOf(work.durationEligibleKeys());
        Map<String, Long> history = threshold > 0 && !lookupKeys.isEmpty()
                ? client.findHistoricalDurations(lookupKeys, 10, historyScope).orElse(Map.of()) : Map.of();
        Set<String> local = new HashSet<>();
        for (WorkUnitSpec unit : work.remoteUnits()) {
            Long duration = history.get(unit.key());
            boolean shortClass = work.durationEligibleKeys().contains(unit.key())
                    && duration != null && duration >= 0 && duration < threshold;
            boolean cold = allowColdPlacement && (duration == null || duration < 0);
            if (shortClass || cold) local.add(unit.key());
        }
        return local;
    }

    private static void completeOwnedSessionOnFailure(
            CoordinatorHttpClient client,
            String sessionId,
            LocalFallbackExecutor.LocalExecutionStats localStats,
            LocalFallbackExecutor.LocalExecutionStats lostStats,
            Throwable cause) {
        try {
            client.completeSession(sessionId, new CompleteSessionRequest(
                    localStats.passed() + lostStats.passed(),
                    localStats.failed() + lostStats.failed(),
                    localStats.skipped() + lostStats.skipped(),
                    localStats.serialDurationMs() + lostStats.serialDurationMs(),
                    true,
                    describe(cause)));
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "Failed to mark failed session {0} as completed on coordinator: {1}", sessionId, e.getMessage());
        }
    }

    /** {@code <exception class>: <message>} of {@code cause}, falling back to the first cause that has a message. */
    static String describe(Throwable cause) {
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable cur = cause; cur != null && seen.add(cur); cur = cur.getCause()) {
            if (cur.getMessage() != null && !cur.getMessage().isBlank()) {
                return cur.getClass().getName() + ": " + cur.getMessage();
            }
        }
        return cause != null ? cause.getClass().getName() : null;
    }

    /**
     * Handles one session event. Events of partitions this launcher did not submit (sibling modules sharing a reactor
     * session) are ignored, and each partition's completion is processed once even if replayed.
     */
    private boolean handleCoordinatorEvent(CoordinatorEvent event,
                                      RemoteResultReplayer replayer,
                                      SurefireReportWriter reportWriter,
                                      Set<String> submittedPartitions,
                                      Set<String> pendingPartitions,
                                      List<WorkUnitSpec> lostUnits,
                                      Map<String, WorkUnitSpec> unitsByKey,
                                      PartitionOutcomes outcomes,
                                      CoordinatorHttpClient client,
                                      String sessionId,
                                      List<DownloadedTestLogs> retainedLogs) {
        boolean ownEvent = event.partitionId() != null && submittedPartitions.contains(event.partitionId());
        switch (event.type()) {
            case "test.event" -> {
                if (ownEvent) {
                    replayer.buffer(DistributionJson.convert(event.data(), WorkerTestEventPayload.class));
                }
            }
            case "partition.completed" -> {
                if (ownEvent && pendingPartitions.remove(event.partitionId())) {
                    // Only the attempt that completed the partition is reported, once, with its final outcomes.
                    DownloadedTestLogs logs = downloadTestLogs(client, sessionId, event);
                    boolean retained = false;
                    try {
                        List<WorkerTestEventPayload> replayed =
                                replayer.complete(event.partitionId(), attemptOf(event), unitKeysOf(event), logs.logs());
                        reportWriter.recordPartition(replayed, logs.logs());
                        if (retainedLogs != null) {
                            // The report writer reads the output when the reports are written.
                            retainedLogs.add(logs);
                            retained = true;
                        }
                    } finally {
                        if (!retained) {
                            logs.close();
                        }
                    }
                    outcomes.completed(event, client);
                }
            }
            case "partition.requeued" -> {
                if (ownEvent) {
                    replayer.abandon(event.partitionId());
                }
            }
            case "partition.lost" -> {
                if (!ownEvent || !pendingPartitions.remove(event.partitionId())) {
                    return pendingPartitions.isEmpty();
                }
                // Lost units re-run locally and report themselves; the remote attempt's partial results are dropped.
                replayer.abandon(event.partitionId());
                List<?> rawUnits = event.data() != null && event.data().get("workUnits") instanceof List<?> list ? list : List.of();
                int mapped = 0;
                for (Object item : rawUnits) {
                    // The coordinator reports lost work units by key.
                    WorkUnitSpec unit = item instanceof String key ? unitsByKey.get(key)
                            : DistributionJson.convert(item, WorkUnitSpec.class);
                    if (unit != null) {
                        lostUnits.add(unit);
                        mapped++;
                    }
                }
                if (rawUnits.isEmpty() || mapped < rawUnits.size()) {
                    // Fail closed: tests of this partition could not be identified for a local re-run.
                    outcomes.failures().add("Partition " + event.partitionId() + " was lost and not all of its work units "
                            + "could be identified for a local re-run");
                }
            }
            default -> {
                // ignore other informational events
            }
        }
        return pendingPartitions.isEmpty();
    }

    /**
     * Downloads the test log blob a {@code partition.completed} event names into a fresh temporary directory, deletes
     * it on the coordinator (best effort) and indexes it. Never fails: without logs the partition is replayed without
     * output.
     */
    static DownloadedTestLogs downloadTestLogs(CoordinatorHttpClient client, String sessionId, CoordinatorEvent event) {
        Map<String, Object> data = event.data() != null ? event.data() : Map.of();
        TestOutputState state = outputStateOf(data.get("outputCapture"));
        Object rawRef = data.get("testLogs");
        if (rawRef == null) {
            return new DownloadedTestLogs(new RemoteResultReplayer.PartitionLogs(null, state), null);
        }
        Path dir = null;
        try {
            String sha256 = DistributionJson.convert(rawRef, ArtifactRef.class).sha256();
            if (sha256 == null || sha256.isBlank()) {
                return new DownloadedTestLogs(new RemoteResultReplayer.PartitionLogs(null, state), null);
            }
            dir = Files.createTempDirectory("citrus-test-logs");
            Path gz = dir.resolve("test-logs.gz");
            if (!client.downloadRunBlob(sessionId, sha256, gz)) {
                LOG.log(System.Logger.Level.DEBUG, "Test log {0} of partition {1} is gone from the coordinator",
                        sha256, event.partitionId());
                deleteDirectory(dir);
                return new DownloadedTestLogs(new RemoteResultReplayer.PartitionLogs(null, state), null);
            }
            client.deleteRunBlob(sessionId, sha256);
            TestLogReader reader;
            try {
                reader = TestLogReader.index(gz, dir);
            } finally {
                Files.deleteIfExists(gz);
            }
            return new DownloadedTestLogs(new RemoteResultReplayer.PartitionLogs(reader, state), dir);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            deleteDirectory(dir);
            return new DownloadedTestLogs(RemoteResultReplayer.PartitionLogs.NONE, null);
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not download the test output of partition {0}; "
                    + "its tests are reported without output: {1}", event.partitionId(), e.toString());
            deleteDirectory(dir);
            return new DownloadedTestLogs(RemoteResultReplayer.PartitionLogs.NONE, null);
        }
    }

    private static TestOutputState outputStateOf(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            return TestOutputState.valueOf(String.valueOf(raw));
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    private static void deleteDirectory(Path dir) {
        if (dir == null) {
            return;
        }
        try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.DEBUG, "Could not delete {0}: {1}", path, e.toString());
                }
            });
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "Could not delete {0}: {1}", dir, e.toString());
        }
    }

    /** A partition's indexed test log and the temporary directory holding its spool; {@link #close} removes both. */
    record DownloadedTestLogs(RemoteResultReplayer.PartitionLogs logs, Path dir) implements AutoCloseable {
        @Override
        public void close() {
            if (logs.reader() != null) {
                try {
                    logs.reader().close();
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.DEBUG, "Could not delete a test log spool: {0}", e.toString());
                }
            }
            deleteDirectory(dir);
        }
    }

    private static List<String> keysOf(List<WorkUnitSpec> units) {
        return units.stream().map(WorkUnitSpec::key).toList();
    }

    /** Work unit keys a {@code partition.completed} event lists, or {@code null} for coordinators that do not send them. */
    private static List<String> unitKeysOf(CoordinatorEvent event) {
        Object units = event.data() != null ? event.data().get("workUnits") : null;
        if (!(units instanceof List<?> list)) {
            return null;
        }
        return list.stream().map(String::valueOf).toList();
    }

    private static int attemptOf(CoordinatorEvent event) {
        Object attempt = event.data() != null ? event.data().get("attempt") : null;
        return attempt instanceof Number n ? n.intValue() : 1;
    }

    private void notifyTestPlanExecutionStarted(List<TestExecutionListener> listeners, TestPlan plan) {
        for (TestExecutionListener l : listeners) {
            l.testPlanExecutionStarted(plan);
        }
    }

    private void notifyTestPlanExecutionFinished(List<TestExecutionListener> listeners, TestPlan plan) {
        for (TestExecutionListener l : listeners) {
            l.testPlanExecutionFinished(plan);
        }
    }

    private List<TestExecutionListener> combineListeners(TestExecutionListener[] callListeners) {
        List<TestExecutionListener> all = new ArrayList<>(registeredListeners);
        if (callListeners != null) {
            for (TestExecutionListener l : callListeners) {
                if (!all.contains(l)) {
                    all.add(l);
                }
            }
        }
        return all;
    }

    private record PackagedClasspath(
            List<Path> paths,
            List<ArtifactRef> artifacts,
            Map<String, ClasspathPackager.PackagedArtifact> byDigest) {
    }

    private static Set<String> configuredSelectors(String property) {
        // A method signature can itself contain commas between parameter types.
        return Arrays.stream(System.getProperty(property, "").split(",(?![^()]*\\))"))
                .map(String::trim)
                .filter(selector -> !selector.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    private static List<Path> additionalWorkerClasspath() {
        List<Path> paths = new ArrayList<>();
        for (String entry : System.getProperty(ADDITIONAL_WORKER_CLASSPATH_PROPERTY, "").split(File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            Path path = Path.of(entry).toAbsolutePath().normalize();
            if (!Files.isDirectory(path) && !(Files.isRegularFile(path) && path.toString().endsWith(".jar"))) {
                throw new IllegalArgumentException("Invalid classpath entry in "
                        + ADDITIONAL_WORKER_CLASSPATH_PROPERTY + ": " + path);
            }
            paths.add(path);
        }
        return List.copyOf(paths);
    }

    private static Map<Path, String> mavenOutputDirectories() {
        String encoded = System.getProperty(DistributionSettings.MAVEN_OUTPUT_DIRECTORIES_PROPERTY);
        if (encoded == null) {
            return Map.of();
        }
        Map<String, String> paths = DistributionJson.mapper().readValue(encoded, new TypeReference<>() {});
        Map<Path, String> result = new LinkedHashMap<>();
        paths.forEach((path, artifactId) -> result.put(Path.of(path).normalize(), artifactId));
        return result;
    }

    /** Adds requirements the unit does not already declare, so a test's own {@code @AgentRequirement} wins. */
    /**
     * Adds the module's required capabilities to every remote unit. A unit that requires a capability can only run on a
     * worker that offers it, so it also loses automatic duration-based local placement, the same as a class annotated
     * with {@code @AgentRequirement}. Explicitly pinned local units are left unchanged.
     */
    private static DiscoveredWorkExtractor.ExtractedWork requireModuleCapabilities(
            DiscoveredWorkExtractor.ExtractedWork work, Map<String, String> required) {
        List<WorkUnitSpec> remote = work.remoteUnits().stream().map(unit -> requireCapabilities(unit, required)).toList();
        Set<String> durationEligible = remote.stream()
                .filter(unit -> unit.requiredCapabilities().isEmpty())
                .map(WorkUnitSpec::key)
                .filter(work.durationEligibleKeys()::contains)
                .collect(Collectors.toUnmodifiableSet());
        return new DiscoveredWorkExtractor.ExtractedWork(work.localUnits(), remote, work.hasRemoteOnlyUnits(),
                durationEligible);
    }

    private static WorkUnitSpec requireCapabilities(WorkUnitSpec unit, Map<String, String> required) {
        Map<String, String> capabilities = new LinkedHashMap<>(unit.requiredCapabilities());
        required.forEach(capabilities::putIfAbsent);
        return new WorkUnitSpec(unit.key(), unit.className(), unit.methodName(), unit.testFactoryShard(), capabilities,
                unit.estimatedDurationMs(), unit.enclosingClassNames(), unit.isolated());
    }

    /**
     * The JUnit launcher this JVM runs on when the module's JUnit Platform is older than 6, the version of the workers.
     * Its test engines call internals that the workers' platform no longer has, so they need a JVM of their own with the
     * module's platform. Surefire keeps the launcher off the test classpath, so it has to be sent along.
     */
    private static Optional<Path> olderJUnitLauncher() {
        ClassLoader tests = Thread.currentThread().getContextClassLoader();
        if (tests.getResource("org/junit/platform/engine/TestEngine.class") == null
                || tests.getResource("org/junit/platform/engine/CancellationToken.class") != null) {
            return Optional.empty();
        }
        try {
            return Optional.of(Path.of(Launcher.class.getProtectionDomain().getCodeSource().getLocation().toURI()));
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Cannot locate the JUnit launcher", e);
        }
    }

    private static WorkUnitSpec requireJava(WorkUnitSpec unit, TestJvmClasspath.JavaRelease release,
                                            boolean requireJvmLayout) {
        Map<String, String> capabilities = new LinkedHashMap<>(unit.requiredCapabilities());
        release.requireWorker(capabilities);
        if (requireJvmLayout) {
            capabilities.put(ForkedJvmOptions.LAYOUT_CAPABILITY, "true");
        }
        return new WorkUnitSpec(unit.key(), unit.className(), unit.methodName(), unit.testFactoryShard(), capabilities,
                unit.estimatedDurationMs(), unit.enclosingClassNames(),
                IsolatedTestLock.requiresIsolation(unit, Thread.currentThread().getContextClassLoader()));
    }

    private static PackagedClasspath packageCurrentClasspath(List<Path> classpath,
                                                             Map<Path, String> mavenOutputs) throws IOException {
        List<ArtifactRef> artifacts = new ArrayList<>();
        Map<String, ClasspathPackager.PackagedArtifact> byDigest = new LinkedHashMap<>();
        for (Path path : classpath) {
            ClasspathPackager.PackagedArtifact packaged = ClasspathPackager.packagePath(path, mavenOutputs.get(path));
            artifacts.add(packaged.ref());
            byDigest.putIfAbsent(packaged.ref().sha256(), packaged);
        }
        return new PackagedClasspath(List.copyOf(classpath), artifacts, byDigest);
    }

    private static final java.util.Set<String> HOST_SYSTEM_PROPERTY_PREFIXES = java.util.Set.of(
            "java.", "javax.", "jdk.", "sun.", "os.", "user.", "file.", "path.", "line.",
            "awt.", "native.", "stdout.", "stderr.", "ftp.", "http.", "https.", "socksProxy",
            "gopherProxy", "maven.", "surefire.", "failsafe.", "plexus.", "classworlds.",
            "guice.", "org.slf4j.", "jboss.", "idea.", "eclipse.", "junit.platform.launcher.interceptors",
            "citrus.test.distribution."
    );

    private static final java.util.Set<String> HOST_SYSTEM_PROPERTY_KEYS = java.util.Set.of(
            "basedir", "localRepository", "env", "PID"
    );

    /**
     * The same submission gets the same id when an interrupted build is resumed, so finished work is not repeated. A
     * rerun of failed tests asks for new work and gets its own id.
     */
    private static String submissionId(String reactorSessionId, String moduleName, List<WorkUnitSpec> work, int rerun) {
        String execution = System.getProperty(DistributionSettings.MAVEN_TEST_EXECUTION_PROPERTY);
        if (reactorSessionId == null || execution == null || execution.isBlank()) {
            return UUID.randomUUID().toString();
        }
        List<Object> identity = new ArrayList<>(List.of(reactorSessionId, moduleName, execution,
                work.stream().map(WorkUnitSpec::key).sorted().toList()));
        if (rerun > 0) {
            identity.add(rerun);
        }
        return UUID.nameUUIDFromBytes(DistributionJson.toJson(identity).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static Map<String, String> collectPropagatedProperties() {
        return collectPropagatedProperties(System.getProperties());
    }

    static Map<String, String> collectPropagatedProperties(java.util.Properties source) {
        Map<String, String> props = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            String key = String.valueOf(k);
            if (!isHostOrInternalProperty(key)) {
                props.put(key, String.valueOf(v));
            }
        });
        return props;
    }

    private static boolean isHostOrInternalProperty(String key) {
        if (HOST_SYSTEM_PROPERTY_KEYS.contains(key) || WorkspaceLease.TICKET_PROPERTY.equals(key)) {
            return true;
        }
        for (String prefix : HOST_SYSTEM_PROPERTY_PREFIXES) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static void deleteRecursivelyQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    /**
     * Workspace settings of this module run: the module base directory, declared inputs (already packaged into the
     * host cache), additional worker classpath, declared outputs, fork flag and partition policy.
     */
    record WorkspaceSettings(Path hostBaseDir, Path hostBuildDir, BlobCacheDirectory cache, List<WorkspaceFileSet> inputArtifacts,
                             List<String> outputPaths, boolean explicitFork, boolean requiresWorkerWorkspace, PartitionPolicy partitionPolicy,
                             List<Path> additionalClasspath, Path quarkusModel, String workingDirectory) {

        boolean forkWorkspace() {
            return explicitFork || requiresWorkerWorkspace;
        }

        /**
         * {@code userDir} relative to {@code hostBaseDir} ({@code /}-separated), or empty when it is the module directory
         * or lies outside it. Forked workers reproduce the working directory inside the workspace.
         */
        static String relativeWorkingDirectory(Path hostBaseDir, Path userDir) {
            Path base = hostBaseDir.toAbsolutePath().normalize();
            Path cwd = userDir.toAbsolutePath().normalize();
            if (!cwd.startsWith(base)) {
                // The two may differ only by a symbolic link (e.g. /var vs /private/var on macOS).
                try {
                    base = base.toRealPath();
                    cwd = cwd.toRealPath();
                } catch (IOException | SecurityException e) {
                    return "";
                }
            }
            if (!cwd.startsWith(base) || cwd.equals(base)) {
                return "";
            }
            return base.relativize(cwd).toString().replace('\\', '/');
        }

        private String externalBuildDirectory() {
            return externalBuildDirectory(hostBaseDir, hostBuildDir);
        }

        static String externalBuildDirectory(Path moduleDir, Path buildDir) {
            return buildDir.startsWith(moduleDir) || buildDir.getFileName() == null ? ""
                    : ForkedJvmOptions.EXTERNAL_BUILD_ROOT + buildDir.getFileName();
        }

        ForkedJvmOptions.Layout jvmLayout(TestJvmClasspath launchClasspath) {
            Map<Integer, String> workspaceDirectories = new LinkedHashMap<>();
            String external = externalBuildDirectory();
            if (!external.isEmpty()) {
                for (int i = 0; i < launchClasspath.artifacts().size(); i++) {
                    Path path = launchClasspath.artifacts().get(i);
                    if (Files.isDirectory(path) && path.startsWith(hostBuildDir)) {
                        String suffix = hostBuildDir.relativize(path).toString().replace(File.separatorChar, '/');
                        workspaceDirectories.put(i, suffix.isEmpty() ? external : external + "/" + suffix);
                    }
                }
            }
            return launchClasspath.pathOptions().isEmpty() && workspaceDirectories.isEmpty() && external.isEmpty() ? null
                    : new ForkedJvmOptions.Layout(launchClasspath.classpath(), launchClasspath.pathOptions(), workspaceDirectories);
        }

        /**
         * The host cache directory relative to the module, when it lies inside it, so remote outputs cannot target it.
         */
        List<String> cacheExclusion() {
            return cacheExclusion(hostBaseDir, cache);
        }

        private static List<String> cacheExclusion(Path hostBaseDir, BlobCacheDirectory cache) {
            Path cacheRoot = cache.getRootDir();
            return cacheRoot.startsWith(hostBaseDir) && !cacheRoot.equals(hostBaseDir)
                    ? List.of(hostBaseDir.relativize(cacheRoot).toString().replace('\\', '/'))
                    : List.of();
        }

        BlobCacheDirectory launcherCache() {
            markLauncherOwned(cache);
            return cache;
        }

        static WorkspaceSettings resolve() {
            List<Path> additionalClasspath = additionalWorkerClasspath();
            Path hostBaseDir = resolveHostBaseDir();
            String buildSetting = setting(DistributionSettings.BUILD_DIRECTORY_PROPERTY, null);
            Path hostBuildDir = hostBaseDir.resolve(buildSetting == null ? "target" : buildSetting).normalize();
            String cacheDir = setting(DistributionSettings.CACHE_DIR_PROPERTY, DistributionSettings.CACHE_DIR_ENV);
            BlobCacheDirectory cache = new BlobCacheDirectory(hostBuildDir.resolve(
                    cacheDir == null ? ".citrus-dist/cache" : cacheDir));
            List<String> internal = new ArrayList<>(List.of("target/.citrus-dist-outputs", "target/.citrus-dist"));
            internal.add(hostBaseDir.relativize(HostOutputCommitter.outputsDirectory(hostBaseDir, hostBuildDir))
                    .toString().replace('\\', '/'));
            if (hostBuildDir.startsWith(hostBaseDir)) {
                internal.add(hostBaseDir.relativize(hostBuildDir.resolve(".citrus-dist")).toString().replace('\\', '/'));
            }
            internal.addAll(cacheExclusion(hostBaseDir, cache));

            List<DistributionSettings.DeclaredPathSpec> declaredInputs = DistributionSettings.parseDeclaredPaths(
                    setting(DistributionSettings.INPUTS_PROPERTY, DistributionSettings.INPUTS_ENV));
            List<WorkspaceFileSet> inputs = new ArrayList<>();
            for (DistributionSettings.DeclaredPathSpec input : declaredInputs) {
                try {
                    WorkspacePackager.packageInputToCacheLazily(() -> {
                        markLauncherOwned(cache);
                        return cache;
                    }, hostBaseDir, input.relativePath(), input.optional(), internal).ifPresent(inputs::add);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException("Failed to package declared input '" + input.relativePath() + "'", e);
                }
            }
            List<String> outputs = DistributionSettings.parseDeclaredOutputPaths(
                            setting(DistributionSettings.OUTPUTS_PROPERTY, DistributionSettings.OUTPUTS_ENV)).stream()
                    .map(spec -> WorkspacePackager.validateRelativePath(spec.relativePath()))
                    .toList();
            for (String output : outputs) {
                // Outputs are never written through links; fail now rather than after the remote run.
                Path link = BlobCacheDirectory.findSymlinkComponent(hostBaseDir, hostBaseDir.resolve(output));
                if (link != null) {
                    throw new IllegalArgumentException("Declared output '" + output
                            + "' passes through a symbolic link or junction: " + link);
                }
            }
            if (!outputs.isEmpty()) {
                markLauncherOwned(cache);
            }
            boolean fork = DistributionSettings.parseForkWorkspace(
                    setting(DistributionSettings.FORK_PROPERTY, DistributionSettings.FORK_ENV));
            PartitionPolicy policy = DistributionSettings.parsePartitionPolicy(
                    setting(DistributionSettings.PARTITION_POLICY_PROPERTY, DistributionSettings.PARTITION_POLICY_ENV));
            Path quarkusModel = QuarkusBootstrapInputs.findModel(hostBaseDir);
            // Inputs and the Quarkus model need a private workspace. Extra classpath entries need a JVM classpath.
            Path cwd = Path.of(System.getProperty("user.dir", "")).toAbsolutePath().normalize();
            String workingDirectory = relativeWorkingDirectory(hostBaseDir, cwd);
            String external = externalBuildDirectory(hostBaseDir, hostBuildDir);
            if (workingDirectory.isEmpty() && !external.isEmpty()) {
                workingDirectory = externalWorkingDirectory(hostBuildDir, cwd, external);
            }
            return new WorkspaceSettings(hostBaseDir, hostBuildDir, cache, List.copyOf(inputs), outputs,
                    fork, quarkusModel != null || !additionalClasspath.isEmpty() || !declaredInputs.isEmpty()
                            || !outputs.isEmpty() || !external.isEmpty(), policy, additionalClasspath, quarkusModel, workingDirectory);
        }

        private static String externalWorkingDirectory(Path buildDir, Path cwd, String workspaceBuildDir) {
            if (!cwd.startsWith(buildDir)) {
                try {
                    buildDir = buildDir.toRealPath();
                    cwd = cwd.toRealPath();
                } catch (IOException | SecurityException e) {
                    return "";
                }
            }
            if (!cwd.startsWith(buildDir)) {
                return "";
            }
            String relative = buildDir.relativize(cwd).toString().replace(File.separatorChar, '/');
            return relative.isEmpty() ? workspaceBuildDir : workspaceBuildDir + "/" + relative;
        }

        /**
         * Claims the host cache before using it, so it cannot be shared with a worker.
         */
        private static void markLauncherOwned(BlobCacheDirectory cache) {
            try {
                String owner = BlobCacheDirectory.recordOwnerIfAbsent(cache.getRootDir(), BlobCacheDirectory.OWNER_LAUNCHER);
                if (!BlobCacheDirectory.OWNER_LAUNCHER.equals(owner) && !BlobCacheDirectory.OWNER_COORDINATOR.equals(owner)) {
                    throw new IllegalStateException("Host cache directory " + cache.getRootDir()
                            + " is marked as owned by " + owner + ". Choose a separate launcher cache directory.");
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException("Could not mark host cache " + cache.getRootDir()
                        + " as owned by the launcher", e);
            }
        }

        /**
         * {@code citrus.test.distribution.basedir}, else {@code basedir}, else {@code user.dir}.
         */
        static Path resolveHostBaseDir() {
            for (String key : List.of(DistributionSettings.BASEDIR_PROPERTY, "basedir", "user.dir")) {
                String value = System.getProperty(key);
                if (value != null && !value.isBlank() && !isPlaceholder(value)) {
                    return Path.of(value).toAbsolutePath().normalize();
                }
            }
            return Path.of("").toAbsolutePath();
        }

        /**
         * The value of a setting: the system property when set to a non-blank value, otherwise the environment
         * variable. Blank values and unresolved {@code ${...}} placeholders count as unset (the root POM passes the
         * properties through to Surefire even when undefined); {@code none} clears a path list explicitly, and the
         * Maven extension writes the resolved winner, including {@code none} for a cleared list.
         */
        static String setting(String property, String env) {
            String value = System.getProperty(property);
            if (value != null && !value.isBlank() && !isPlaceholder(value.trim())) {
                return value;
            }
            String fromEnv = env != null ? System.getenv(env) : null;
            return fromEnv == null || fromEnv.isBlank() ? null : fromEnv;
        }

        private static boolean isPlaceholder(String value) {
            return value.startsWith("${") && value.endsWith("}");
        }
    }

    /**
     * Results of this launcher's partitions: runner failures and staged outputs, finished once all partitions ended.
     */
    private record PartitionOutcomes(HostOutputCommitter committer, BlobCacheDirectory cache, WorkerCoverage coverage,
                                     List<String> failures) {

        /** {@code coverage} is {@code null} when the build does not measure any. */
        PartitionOutcomes(HostOutputCommitter committer, BlobCacheDirectory cache, WorkerCoverage coverage) {
            this(committer, cache, coverage, new ArrayList<>());
        }

        void completed(CoordinatorEvent event, CoordinatorHttpClient client) {
            Map<String, Object> data = event.data() != null ? event.data() : Map.of();
            if (!"COMPLETED".equals(String.valueOf(data.get("state")))) {
                failures.add("Partition " + event.partitionId() + " failed: " + data.getOrDefault("errorMessage", "no details"));
                return;
            }
            Object rawOutputs = data.getOrDefault("outputArtifacts", List.of());
            try {
                List<WorkspaceFileSet> outputs = new ArrayList<>(DistributionJson.mapper().convertValue(rawOutputs,
                        new tools.jackson.core.type.TypeReference<List<WorkspaceFileSet>>() { }));
                if (coverage != null) {
                    collectCoverage(event, client, outputs);
                }
                for (WorkspaceFileSet output : outputs) {
                    String sha256 = output.artifact().sha256();
                    if (cache.getVerifiedPath(sha256) == null) {
                        Path download = cache.newTempFile("output-");
                        try {
                            client.downloadBlobToFile(event.sessionId(), sha256, download);
                            cache.putFromFile(sha256, download);
                        } finally {
                            Files.deleteIfExists(download);
                        }
                    }
                }
                committer.recordPartitionOutputs(event.partitionId(), outputs, cache);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failures.add("Interrupted while collecting outputs of partition " + event.partitionId());
            } catch (IOException | RuntimeException e) {
                failures.add("Failed to collect outputs of partition " + event.partitionId() + ": " + e.getMessage());
            }
        }

        /** Takes the execution data out of {@code outputs}: unlike a declared output, every partition returns its own. */
        private void collectCoverage(CoordinatorEvent event, CoordinatorHttpClient client, List<WorkspaceFileSet> outputs)
                throws InterruptedException {
            WorkspaceFileSet returned = outputs.stream()
                    .filter(output -> JacocoAgent.DATA_PATH.equals(output.relativePath())).findFirst().orElse(null);
            if (returned == null) {
                coverage.missing(event.partitionId(), "the worker returned none");
                return;
            }
            outputs.remove(returned);
            Path download = null;
            try {
                Path target = Files.createTempFile("citrus-coverage", ".exec");
                download = target;
                String sha256 = returned.artifact().sha256();
                if (!TransferRetry.retry(() -> client.downloadRunBlob(event.sessionId(), sha256, target))) {
                    coverage.missing(event.partitionId(), "it is gone from the coordinator");
                    return;
                }
                client.deleteRunBlob(event.sessionId(), sha256);
                coverage.add(event.partitionId(), download);
            } catch (IOException e) {
                coverage.missing(event.partitionId(), e.toString());
            } finally {
                deleteFile(download);
            }
        }

        private static void deleteFile(Path file) {
            try {
                if (file != null) {
                    Files.deleteIfExists(file);
                }
            } catch (IOException e) {
                LOG.log(System.Logger.Level.DEBUG, "Could not delete {0}: {1}", file, e.toString());
            }
        }

        /**
         * Commits the staged outputs when every partition succeeded and no outputs conflict; otherwise writes nothing.
         *
         * @return the failure to report, or {@code null}
         */
        RuntimeException finish() {
            List<String> problems = new ArrayList<>(failures);
            committer.conflictError().ifPresent(problems::add);
            if (coverage != null) {
                problems.addAll(coverage.failures());
            }
            if (!problems.isEmpty()) {
                committer.discardStaging();
                return new IllegalStateException("Distributed test execution failed; no outputs were written to the module:"
                        + System.lineSeparator() + String.join(System.lineSeparator(), problems));
            }
            try {
                committer.commitOrRollback();
                if (coverage != null) {
                    coverage.write();
                    if (!coverage.failures().isEmpty()) {
                        return new IllegalStateException(String.join(System.lineSeparator(), coverage.failures()));
                    }
                }
                return null;
            } catch (IOException | RuntimeException e) {
                return new IllegalStateException("Failed to write remote outputs into the module: " + e.getMessage(), e);
            }
        }
    }
}
