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

package org.citrusframework.junit.jupiter.regression;

import org.citrusframework.TestCase;
import org.citrusframework.annotations.CitrusResource;
import org.citrusframework.annotations.CitrusTest;
import org.citrusframework.context.TestContext;
import org.citrusframework.junit.jupiter.CitrusSupport;
import org.citrusframework.report.TestListener;
import org.citrusframework.report.TestListeners;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class MethodAssumptionTest {

    @Test
    void reportsAnAbortedCitrusMethodToJUnit() {
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(AbortedSample.class))
                .build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);

        assertEquals(1, listener.getSummary().getTestsAbortedCount());
        assertEquals(0, listener.getSummary().getTestsFailedCount());

        var skipped = ArgumentCaptor.forClass(TestCase.class);
        verify(AbortedSample.events).onTestSkipped(skipped.capture());
        verify(AbortedSample.events, never()).onTestFailure(any(), any());
        assertTrue(skipped.getValue().getTestResult().isSkipped());
    }

    @CitrusSupport
    static class AbortedSample {
        private static TestListener events;

        @Test
        @CitrusTest
        void skipInsideMethod(@CitrusResource TestContext context) {
            events = mock(TestListener.class);
            var listeners = new TestListeners();
            listeners.addTestListener(events);
            context.setTestListeners(listeners);
            Assumptions.assumeTrue(false, "fixture prerequisite is unavailable");
        }
    }
}
