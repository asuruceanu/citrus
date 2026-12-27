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

package org.citrusframework.distribution.logs;

import org.citrusframework.distribution.model.FailureOutput;
import org.citrusframework.distribution.model.TestOutputState;

/**
 * A byte budget shared by the failed tests of one batch (or one local module run). Thread-safe.
 */
public class FailureOutputBudget {

    private final long limit;
    private long used;

    public FailureOutputBudget(long bytes) {
        this.limit = bytes;
    }

    /**
     * Claims room for the output. Returns it unchanged when it fits, otherwise a {@code BUDGET_EXCEEDED} output.
     */
    public synchronized FailureOutput claim(FailureOutput output) {
        if (output.keptBytes() == 0L) {
            return output;
        }
        if (used + output.keptBytes() <= limit) {
            used += output.keptBytes();
            return output;
        }
        return FailureOutput.of(TestOutputState.BUDGET_EXCEEDED);
    }
}
