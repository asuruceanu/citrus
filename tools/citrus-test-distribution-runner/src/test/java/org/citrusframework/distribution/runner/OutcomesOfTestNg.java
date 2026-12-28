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

package org.citrusframework.distribution.runner;

import org.testng.IRetryAnalyzer;
import org.testng.ITestResult;
import org.testng.SkipException;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * TestNG tests that end in different ways. They have a file of their own, because Surefire would run them as part of an
 * enclosing test class. The name must not start or end with "Test" for the same reason.
 */
final class OutcomesOfTestNg {

    private OutcomesOfTestNg() {
    }

    public static class Tests {
        private int attempts;

        @DataProvider
        public Object[][] rows() {
            return new Object[][] {{"one"}, {"two"}};
        }

        @Test(dataProvider = "rows")
        public void row(String value) {
        }

        @Test(invocationCount = 3, threadPoolSize = 3)
        public void repeated() {
        }

        @Test(retryAnalyzer = RetryOnce.class)
        public void retried() {
            if (attempts++ == 0) {
                throw new AssertionError("first attempt");
            }
        }

        @Test
        public void skips() {
            throw new SkipException("not here");
        }

        @Test
        public void fails() {
            throw new AssertionError("expected");
        }
    }

    public static class RetryOnce implements IRetryAnalyzer {
        private boolean retried;

        @Override
        public boolean retry(ITestResult result) {
            boolean again = !retried;
            retried = true;
            return again;
        }
    }

    public static class FailingSetup {
        @BeforeMethod
        public void setUp() {
            throw new IllegalStateException("setup failed");
        }

        @Test
        public void neverRuns() {
        }
    }
}
