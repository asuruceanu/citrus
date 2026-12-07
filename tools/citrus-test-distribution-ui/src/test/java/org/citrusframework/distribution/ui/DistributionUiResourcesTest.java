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

package org.citrusframework.distribution.ui;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DistributionUiResourcesTest {

    @Test
    void packagesTheDashboardGuideAndItsScreenshots() throws IOException {
        String root = "META-INF/resources/dist-ui/help/";
        var resources = getClass().getClassLoader();
        try (InputStream guide = resources.getResourceAsStream(root + "index.html")) {
            assertThat(guide).isNotNull();
            String html = new String(guide.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(html).contains("Citrus Test Distribution dashboard guide", "images/ctd/overview.png");
            var images = java.util.regex.Pattern.compile("<img[^>]+src=\"(images/[^\"]+)\"").matcher(html);
            while (images.find()) {
                assertThat(resources.getResource(root + images.group(1))).as(images.group(1)).isNotNull();
            }
        }
    }

    @Test
    void packagesAuthenticationAndAdministrationModules() {
        var resources = getClass().getClassLoader();
        for (String module : java.util.List.of("account/api-credentials.js", "account/change-password.js", "account/profile.js",
                "admin/providers.js", "admin/provisioner-credentials.js", "admin/users.js",
                "auth/client.js", "auth/forms.js", "auth/login.js",
                "auth/logout.js", "auth/navigation.js", "auth/recovery.js",
                "auth/register.js", "auth/setup.js")) {
            assertThat(resources.getResource("META-INF/resources/dist-ui/" + module)).as(module).isNotNull();
        }
    }

    @Test
    void shouldPackageDistUiStaticAssetsWithFixedTemplateEvaluator() throws IOException {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();

        try (InputStream index = cl.getResourceAsStream("META-INF/resources/dist-ui/index.html");
             InputStream theme = cl.getResourceAsStream("META-INF/resources/dist-ui/theme.css");
             InputStream styles = cl.getResourceAsStream("META-INF/resources/dist-ui/styles.css");
             InputStream app = cl.getResourceAsStream("META-INF/resources/dist-ui/app.js");
             InputStream chart = cl.getResourceAsStream("META-INF/resources/dist-ui/usage-chart.js");
             InputStream htm = cl.getResourceAsStream("META-INF/resources/dist-ui/vendor/htm-mini.js")) {

            assertThat(index).isNotNull();
            assertThat(styles).isNotNull();
            assertThat(app).isNotNull();
            assertThat(chart).isNotNull();
            assertThat(htm).isNotNull();

            String stylesText = new String(styles.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(theme).isNotNull();
            assertThat(new String(theme.readAllBytes(), StandardCharsets.UTF_8)).contains("--citrus-orange: #f5921d");
            assertThat(stylesText)
                    .contains(".btn-danger")
                    .contains(".session-failure-banner")
                    .contains(".pager {")
                    .contains(".worker-cache-panel")
                    .containsPattern("(?s)\\.overview-worker-badges\\s*\\{[^}]*display:\\s*flex;[^}]*align-items:\\s*center;");

            String appText = new String(app.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(appText)
                    .contains("Inspect distributed build sessions, artifact cache hit rates, and test outcomes.")
                    .doesNotContain("Inspect distributed Maven & JBang reactor runs, classpath cache hit rates, and test outcomes.")
                    .contains("data-view=${id}", "navItem('usage', 'Historical Usage'")
                    .contains("navItem('workers', 'Workers'", "navItem('pools', 'Worker Pools'")
                    .doesNotContain("Workers Pool", "Agent Pools")
                    .doesNotContainIgnoringCase("Connecting Builds")
                    .doesNotContainIgnoringCase("project groups")
                    .doesNotContainIgnoringCase("access control")
                    .doesNotContain("minSize", "maxSize")
                    .contains("renderAgentPools", "renderHistoricalUsage", "apiPut", "apiDelete")
                    .contains("/api/v1/agent-pools", "/api/v1/agent-pools/priority", "/api/v1/usage")
                    .contains("POOL_CAPABILITY_MISMATCH", "POOL_DELETED", "KEY_REVOKED")
                    .contains("Waiting for test execution requests", "activeTestDisplay")
                    .contains("renderWorkerCacheTelemetry")
                    .contains("lowDiskSpace")
                    .contains("freeSpaceBufferBytes")
                    .contains("evictedBlobsTotal")
                    .contains("if (state.workerStateFilter === 'LOW_DISK') {", "if (!isLowDisk(w)) return false;")
                    .contains("state.workerStateFilter = st", "st === 'LOW_DISK' ? 'LOW DISK' : st")
                    .contains("if (!Number.isFinite(buffer) || buffer <= 0) return 100;")
                    .containsPattern("usableLabel = Number\\(c\\.usableDiskBytes\\) < 0 [^\\n]+\\s*\\? 'N/A'")
                    .contains("workerGroups.map(renderPoolHealth)", "online.filter(isLowDisk)", "Worker Health by Pool")
                    .contains("w.state !== 'OFFLINE' && w.cacheStats && w.cacheStats.lowDiskSpace")
                    .contains("const lowDisk = isLowDisk(w);")
                    .contains("worker-cache-panel ${lowDisk ? 'low-disk' : ''}",
                            "worker-cache-bar-fill ${lowDisk ? 'low-disk' : ''}",
                            "${lowDisk ? html` <span class=\"badge badge-failed\">LOW DISK</span>` : null}")
                    .containsPattern("(?s)else if \\(shouldPollWorkers\\(\\)\\) \\{[^}]*pollWorkers\\(\\);")
                    .contains("return state.sseConnected && !state.authError && (state.view === 'overview' || state.view === 'workers');")
                    .containsPattern("(?s)function loadWorkers\\(\\).*?apiGet\\('/api/v1/workers'\\).*?state\\.workers")
                    .containsPattern("(?s)function pollWorkers\\(\\).*?if \\(await loadWorkers\\(\\) && shouldPollWorkers\\(\\)\\) \\{\\s+renderApp\\(\\);")
                    .contains("name=\"splitAheadWorkers\"", "Split-ahead headroom", "Headroom")
                    .contains("data-action=\"drain-worker\"", "/drain", "This cannot be undone.")
                    .contains("data-focus-id=${`drain-mobile-${w.workerId}`}")
                    .contains("worker.offline")
                    .contains("session.aborted")
                    .contains("/abort")
                    .contains("POLL_INTERVAL_MS")
                    .contains("EventSource.CLOSED")
                    .contains("function requireApiAccess(response)", "The dashboard needs authenticated access")
                    .doesNotContain("commitAuthToken", "auth-token-input")
                    .contains("renderHistoryRuns", "/api/v1/tests/history/runs", "Open session")
                    .contains("forkWorkspace")
                    .contains("inputPaths")
                    .contains("producedOutputs")
                    .contains("errorMessage")
                    .contains("safeDecodeSegment")
                    .contains("collectLatestTestFailures")
                    .contains("function countTestExecutions(", "Distinct tests by location")
                    .doesNotContain("retried attempt")
                    .contains("session.failureReason")
                    .contains("session-failure-banner")
                    .contains("refreshInFlight")
                    .contains("DETAIL_MIN_INTERVAL_MS")
                    .contains("detailRequestSeq")
                    .contains("detailTimer")
                    .contains("moduleColor")
                    .contains("session-modules")
                    .contains("<title>")
                    .contains("fitBarLabel")
                    .contains("class=\"waterfall-worker-label\"", "aria-label=${laneLabel}", "originHint(laneLabel)",
                            "${fitWorkerLaneLabel(workerLabel)}")
                    .contains("partitionTiming")
                    .contains("function paginate(")
                    .contains("function loadHistory(")
                    .contains("HISTORY_MIN_INTERVAL_MS")
                    // A table returns to its first page when the session or a filter it shows changes.
                    .contains("function paginate(key, items, pageSize = 25, context = '')")
                    .contains("paginate('sessions', filtered, 25, `${state.sessionStatusFilter}|${q}`)")
                    .contains("paginate('partitions', filtered, 25, JSON.stringify([sessionId, query, filters.state, filters.sort, filters.module]))")
                    .contains("paginate('tests', filteredTests, 50, `${state.selectedSessionId}|${state.testStatusFilter}|${localOnly}|${tq}`)")
                    .contains("paginate('history', filtered, 25,", "historyPage.controls")
                    .contains("class=\"pager\"");

            String htmText = new String(htm.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(htmText)
                    .contains("export function html")
                    .contains("fields[built[i++] - 1]");
        }
    }

    @Test
    void shouldShowSavedOutputOfFailedTests() throws IOException {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();

        try (InputStream styles = cl.getResourceAsStream("META-INF/resources/dist-ui/styles.css");
             InputStream app = cl.getResourceAsStream("META-INF/resources/dist-ui/app.js")) {

            assertThat(styles).isNotNull();
            assertThat(app).isNotNull();

            String appText = new String(app.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(appText)
                    // Endpoints: summaries for the log icons, one log per test when its Logs tab opens.
                    .contains("/test-logs`", "/test-logs/${encodeURIComponent(t.id)}")
                    .contains("function loadTestLogSummaries(", "row?.state === 'CAPTURED'", "function ensureTestLog(")
                    // Shareable link: #session/<id>/<tab>/<executionId>[/logs]
                    .contains("function testExecutionRoute()", "link.tab === 'logs' ? '/logs' : ''", "parts[4] === 'logs'")
                    .contains("function resolveLinkedTestExecution()", "function detailRouteOf(hash)")
                    // Opening, closing or switching tabs in a test window keeps the scroll position of the page behind it.
                    .contains("detailRouteOf(buildHash())", "const samePage = route === renderedRoute;")
                    // A not-found log is fetched again when the tab reopens or a live session refreshes.
                    .contains("cached.status !== 'error' && cached.status !== 'missing'", "function refreshMissingTestLog()")
                    .contains("const tab = state.selectedTestExecution.status === 'FAILED' ? executionTab : 'failure';")
                    // Failure and Logs tabs for failed tests only, with keyboard support.
                    .contains("const failed = t.status === 'FAILED';", "role=\"tablist\"", "role=\"tab\"", "role=${failed ? 'tabpanel' : undefined}")
                    .contains("aria-selected=${String(selected)}", "ArrowRight:", "ArrowLeft:")
                    .contains("openTestExecution(f, 'logs')", ">View logs</button>", "openTestExecution(t, 'logs')")
                    // Log view: filter, search, wrap, copy, download, jump to top.
                    .contains("['ALL', 'All'], ['OUT', 'Output'], ['ERR', 'Errors']")
                    .contains("stepLogMatch(e.shiftKey ? -1 : 1)", "`${current + 1} of ${total}`")
                    .contains("STORAGE_LOG_WRAP_KEY", "copyDashboardText(logPlainText(entry)", "URL.createObjectURL(new Blob(")
                    .contains(">Jump to top</button>", "tabindex=\"0\"", "aria-label=${label}", "Output of ${shortClass(t.className)}#${t.testName}")
                    .contains("Trimmed: showing", "More of it (up to 1 MiB) is in", ">Copy name</button>", "not kept ···")
                    .contains("function stripAnsi(text)", "/ERROR|Exception|Caused by/", "/WARN/")
                    // Calm lines instead of an empty log box.
                    .contains("This test printed no output.")
                    .contains("Output was not saved for this test because many tests in its batch failed.",
                            "Its output is in the Surefire report ${log.reportFile}.")
                    .contains("Output capture is not available for tests run inside the worker (forkMode=AUTO). Batches that run in their own process are captured.")
                    .contains("Output capture is turned off for this build.")
                    .contains("No output was saved for this test.")
                    .contains("Could not load the log.", ">Try again</button>", "class=\"log-skeleton\"")
                    // Colour is never the only signal: stderr, error and warning lines get a gutter glyph and a
                    // label that screen readers read (hidden visually), in both themes.
                    .contains("function logLineCue(line)", "class=\"log-mark\" aria-hidden=\"true\"",
                            "class=\"sr-only\"", "'standard error'", "'error'", "'warning'")
                    // Log text is rendered as text nodes, never as markup.
                    .doesNotContain("innerHTML");

            String stylesText = new String(styles.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(stylesText)
                    .contains(".log-body {", ".log-body.wrap .log-text", ".log-err .log-ln", ".log-error .log-ln", ".log-warn .log-ln")
                    .contains(".log-gap", ".log-match.current", ".log-skeleton", ".log-indicator", ".modal-tabs")
                    .contains("@media (prefers-reduced-motion: reduce)")
                    .contains(".sr-only {", ".log-mark {", ".log-error .log-mark", ".log-warn .log-mark", ".log-err .log-mark");
        }
    }
}
