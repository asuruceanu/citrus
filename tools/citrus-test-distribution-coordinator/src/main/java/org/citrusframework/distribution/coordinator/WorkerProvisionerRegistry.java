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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.citrusframework.distribution.provisioning.ProviderDescriptor;
import org.citrusframework.distribution.provisioning.WorkerProvisioner;

/** Installed worker providers, discovered once on the coordinator runtime classpath. */
public final class WorkerProvisionerRegistry {

    private final Map<String, WorkerProvisioner> providers = new TreeMap<>();
    private final Map<String, String> unavailable = new TreeMap<>();
    private final List<ProviderDescriptor> descriptors = new ArrayList<>();
    private final List<String> diagnostics = new ArrayList<>();

    private record Entry(WorkerProvisioner provider, ProviderDescriptor descriptor) {
    }

    public static WorkerProvisionerRegistry load() {
        return new WorkerProvisionerRegistry(ServiceLoader.load(WorkerProvisioner.class));
    }

    static WorkerProvisionerRegistry load(ClassLoader loader) {
        return new WorkerProvisionerRegistry(ServiceLoader.load(WorkerProvisioner.class, loader));
    }

    private WorkerProvisionerRegistry(ServiceLoader<WorkerProvisioner> services) {
        Map<String, List<Entry>> byId = new TreeMap<>();
        var iterator = services.iterator();
        while (true) {
            try {
                if (!iterator.hasNext()) break;
            } catch (ServiceConfigurationError | LinkageError e) {
                diagnostics.add("Cannot enumerate worker provider service entries: " + e.getClass().getSimpleName());
                break;
            }
            WorkerProvisioner provider;
            try {
                provider = iterator.next();
            } catch (ServiceConfigurationError | LinkageError e) {
                diagnostics.add("Check the worker provider service entry and installed JARs: " + e.getMessage());
                continue;
            }

            try {
                var descriptor = Objects.requireNonNull(provider.descriptor());
                byId.computeIfAbsent(descriptor.id(), key -> new ArrayList<>()).add(new Entry(provider, descriptor));
            } catch (RuntimeException | LinkageError | ServiceConfigurationError e) {
                // Descriptor initialization can fail inside third-party code. Avoid logging provider exception data.
                diagnostics.add("Check the descriptor supplied by " + provider.getClass().getName()
                        + " (" + e.getClass().getSimpleName() + ")");
            }
        }
        byId.forEach(this::register);
        diagnostics.addAll(unavailable.values());
    }

    private void register(String id, List<Entry> entries) {
        if (entries.size() > 1) {
            String classes = entries.stream().map(entry -> entry.provider().getClass().getName())
                    .sorted().collect(Collectors.joining(", "));
            unavailable.put(id, "Duplicate worker provider ID '" + id + "' claimed by " + classes
                    + ". Install only one implementation for this ID.");
            return;
        }
        Entry entry = entries.getFirst();
        if (entry.descriptor().version() != ProviderDescriptor.CURRENT_VERSION) {
            unavailable.put(id, "Worker provider '" + id + "' uses descriptor version " + entry.descriptor().version()
                    + ". Install a provider supporting version " + ProviderDescriptor.CURRENT_VERSION + ".");
            return;
        }
        providers.put(id, entry.provider());
        descriptors.add(entry.descriptor());
    }

    /** Available providers in stable ID order; an independently managed installation may have none. */
    public List<ProviderDescriptor> descriptors() {
        return List.copyOf(descriptors);
    }

    public List<String> diagnostics() {
        return List.copyOf(diagnostics);
    }

    /** Resolves a binding for a provider operation. Persisted records can be read independently. */
    public WorkerProvisioner require(String id) {
        var provider = providers.get(id);
        if (provider == null) {
            throw new IllegalStateException(unavailable.getOrDefault(id,
                    "Worker provider '" + id + "' is unavailable. Install its JAR on the coordinator classpath."));
        }
        return provider;
    }
}
