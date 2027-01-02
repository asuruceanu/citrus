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

package org.citrusframework.base.report;

/**
 * A test action listener that passes its events on to a flow reporter of its own. Test actions find the reporter with this
 * interface, for example to mask a test variable whose name does not tell that it is a secret.
 *
 * @since 5.4
 */
public interface TestFlowReporterProvider {

    /**
     * Gets the flow reporter that receives the events of this listener.
     */
    TestFlowReporter getTestFlowReporter();
}
