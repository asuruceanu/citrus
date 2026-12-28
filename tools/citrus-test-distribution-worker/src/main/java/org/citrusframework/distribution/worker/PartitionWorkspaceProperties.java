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

package org.citrusframework.distribution.worker;

import java.nio.file.Path;
import java.util.Map;

import org.citrusframework.distribution.config.PathRewriter;
import org.citrusframework.distribution.workspace.WorkspaceLease;

/** System properties that tell a partition's tests where their workspace is. */
final class PartitionWorkspaceProperties {

    private PartitionWorkspaceProperties() {
    }

    /**
     * The assignment's properties with {@code ${citrus.dist.workspace}} expanded and {@code basedir} set to the
     * workspace.
     */
    static Map<String, String> workspaceOverrides(Map<String, String> assigned, Path workspaceDir) {
        Map<String, String> overrides = PathRewriter.expandWorkspaceProperties(
                assigned != null ? assigned : Map.of(), workspaceDir);
        overrides.put("basedir", workspaceDir.toAbsolutePath().normalize().toString());
        return overrides;
    }

    static boolean workspaceLeaseRequested(Map<String, String> assigned) {
        return assigned != null && Boolean.parseBoolean(assigned.get(WorkspaceLease.ENABLED_PROPERTY));
    }

    static void addWorkspaceLeaseTicket(Map<String, String> properties, WorkerWorkspaceRegistry.Workspace workspace) {
        Path ticket = workspace.leaseTicket();
        if (ticket == null) {
            properties.remove(WorkspaceLease.TICKET_PROPERTY);
        } else {
            properties.put(WorkspaceLease.TICKET_PROPERTY, ticket.toString());
        }
    }
}
