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

package org.citrusframework.websocket.integration;

import java.util.List;

import org.citrusframework.container.SequenceBeforeTest;
import org.citrusframework.context.TestContext;
import org.citrusframework.endpoint.Endpoint;

/**
 * Publishes the connection settings of Spring-managed servers, such as {@code <name>.port}, as test variables
 * before each test so XML DSL tests can address servers that bind a dynamic port.
 */
public class ExposeServerPortsBeforeTest extends SequenceBeforeTest {

    private final List<Endpoint> servers;

    public ExposeServerPortsBeforeTest(List<Endpoint> servers) {
        this.servers = List.copyOf(servers);
    }

    @Override
    public void doExecute(TestContext context) {
        servers.forEach(server -> server.exposeConnectionSettings(context));
    }
}
