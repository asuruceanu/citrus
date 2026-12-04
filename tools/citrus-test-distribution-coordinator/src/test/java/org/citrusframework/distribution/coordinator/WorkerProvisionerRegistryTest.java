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

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.citrusframework.distribution.provisioning.ProviderDescriptor;
import org.citrusframework.distribution.provisioning.ProviderDescriptor.ValidationError;
import org.citrusframework.distribution.provisioning.WorkerProvisioner;
import org.citrusframework.distribution.provisioning.WorkerReservation;
import org.citrusframework.distribution.provisioning.WorkerReservation.Lookup;
import org.citrusframework.distribution.provisioning.WorkerReservation.Result;
import org.citrusframework.distribution.provisioning.WorkerReservation.State;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class WorkerProvisionerRegistryTest {

    @TempDir
    Path services;

    @Test
    void emptyInstallationAllowsStartupAndExplainsMissingBinding() throws IOException {
        var registry = discover();
        assertTrue(registry.descriptors().isEmpty());
        assertTrue(registry.diagnostics().isEmpty());
        var failure = assertThrows(IllegalStateException.class, () -> registry.require("retired"));
        assertTrue(failure.getMessage().contains("retired"));
        assertTrue(failure.getMessage().contains("Install"));
    }

    @Test
    void discoversProviderAndValidatesConfigurationWithoutRequestingCapacity() throws IOException {
        var registry = discover(Fixture.class.getName());
        var provider = registry.require("fixture");
        assertEquals(List.of(provider.descriptor()), registry.descriptors());
        assertEquals(Map.of("os", "linux"), provider.descriptor().profiles().get("small").capabilities());
        assertEquals(List.of(new ValidationError("region", "Choose a region")), provider.validate(Map.of()));
        assertTrue(provider.validate(Map.of("region", "west")).isEmpty());
        assertEquals(State.ABSENT, provider.lookup(new Lookup(reservation(), null)).state());
    }

    @Test
    void duplicateIdExcludesEveryClaimantAndLeavesOtherProvidersAvailable() throws IOException {
        var registry = discover(Duplicate.class.getName(), Other.class.getName(), Fixture.class.getName());
        var failure = assertThrows(IllegalStateException.class, () -> registry.require("fixture"));
        assertTrue(failure.getMessage().contains("fixture"));
        assertTrue(failure.getMessage().contains(Duplicate.class.getName()));
        assertTrue(failure.getMessage().contains(Fixture.class.getName()));
        assertEquals(List.of(failure.getMessage()), registry.diagnostics());
        assertInstanceOf(Other.class, registry.require("other"));
        assertEquals(List.of("other"), registry.descriptors().stream().map(ProviderDescriptor::id).toList());
    }

    @Test
    void incompatibleVersionReportsInstalledAndSupportedVersions() throws IOException {
        var registry = discover(Future.class.getName(), Fixture.class.getName());
        var failure = assertThrows(IllegalStateException.class, () -> registry.require("future"));
        assertTrue(failure.getMessage().contains("future"));
        assertTrue(failure.getMessage().contains("42"));
        assertTrue(failure.getMessage().contains("version " + ProviderDescriptor.CURRENT_VERSION));
        assertEquals(List.of(failure.getMessage()), registry.diagnostics());
        assertInstanceOf(Fixture.class, registry.require("fixture"));
    }

    @Test
    void brokenServiceEntryLeavesUsableProvidersDiscoverable() throws IOException {
        var registry = discover("example.MissingProvisioner", Fixture.class.getName());
        assertInstanceOf(Fixture.class, registry.require("fixture"));
        assertTrue(registry.diagnostics().getFirst().contains("example.MissingProvisioner"));
    }

    @Test
    void reconcilesAnUncertainRequestAndWaitsForConfirmedTermination() throws IOException {
        var provider = discover(Fixture.class.getName()).require("fixture");
        var reservation = reservation();
        Result uncertain = provider.request(reservation);
        assertEquals(State.UNKNOWN, uncertain.state());
        assertNull(uncertain.handle());

        Result recovered = provider.lookup(new Lookup(reservation, null));
        assertEquals(State.QUEUED, recovered.state());
        assertEquals("job-r1", recovered.handle());
        var known = new Lookup(reservation, recovered.handle());
        assertEquals(State.QUEUED, provider.release(known).state());
        assertEquals(State.QUEUED, provider.release(known).state());
        ((Fixture) provider).jobs.put("r1", State.TERMINAL);
        assertEquals(State.TERMINAL, provider.lookup(known).state());
        assertEquals(State.TERMINAL, provider.release(known).state());
    }

    @Test
    void reservationUsesSnapshotOfOriginalSettingsAndRequirements() {
        var settings = new HashMap<>(Map.of("region", "west"));
        var requirements = new HashMap<>(Map.of("os", "linux"));
        var reservation = new WorkerReservation("r1", "session", "pool", 7, settings, requirements);
        settings.clear();
        requirements.clear();
        assertEquals(Map.of("region", "west"), reservation.settings());
        assertEquals(Map.of("os", "linux"), reservation.requirements());
        assertThrows(UnsupportedOperationException.class, () -> reservation.settings().clear());
    }

    private static WorkerReservation reservation() {
        return new WorkerReservation("r1", "session", "pool", 7, Map.of("region", "west"), Map.of("os", "linux"));
    }

    private WorkerProvisionerRegistry discover(String... entries) throws IOException {
        String service = "META-INF/services/" + WorkerProvisioner.class.getName();
        if (entries.length > 0) {
            Path file = services.resolve(service);
            Files.createDirectories(file.getParent());
            Files.write(file, List.of(entries));
        }
        // Isolate service declarations while sharing the SPI and fixture classes with the test.
        try (var loader = new URLClassLoader(new URL[]{services.toUri().toURL()}, getClass().getClassLoader()) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                return name.equals(service) ? findResources(name) : super.getResources(name);
            }
        }) {
            return WorkerProvisionerRegistry.load(loader);
        }
    }

    public static class Fixture implements WorkerProvisioner {
        private final Map<String, State> jobs = new HashMap<>();

        @Override
        public ProviderDescriptor descriptor() {
            return descriptor("fixture", ProviderDescriptor.CURRENT_VERSION);
        }

        static ProviderDescriptor descriptor(String id, int version) {
            var region = new ProviderDescriptor.Field("region", "Region", "choice", true,
                    List.of("west", "east"), Map.of(), "west", "Location of the worker");
            var profile = new ProviderDescriptor.RunnerProfile(1, Map.of("os", "linux"));
            return new ProviderDescriptor(id, "Test provider", version, null, List.of(region), Map.of("small", profile));
        }

        @Override
        public List<ValidationError> validate(Map<String, String> settings) {
            return settings.containsKey("region") ? List.of() : List.of(new ValidationError("region", "Choose a region"));
        }

        @Override
        public Result request(WorkerReservation reservation) {
            jobs.put(reservation.reservationId(), State.QUEUED);
            return new Result(State.UNKNOWN, null, "Dispatch reply lost", Instant.EPOCH);
        }

        @Override
        public Result lookup(Lookup lookup) {
            String id = lookup.reservation().reservationId();
            var state = jobs.getOrDefault(id, State.ABSENT);
            return new Result(state, state == State.ABSENT ? null : "job-" + id, "", Instant.EPOCH);
        }

        @Override
        public Result release(Lookup lookup) {
            // The provider accepted cancellation. Its job state can lag the response.
            return lookup(lookup);
        }
    }

    public static class Duplicate extends Fixture {
    }

    public static class Future extends Fixture {
        @Override
        public ProviderDescriptor descriptor() {
            return descriptor("future", 42);
        }
    }

    public static class Other extends Fixture {
        @Override
        public ProviderDescriptor descriptor() {
            return descriptor("other", ProviderDescriptor.CURRENT_VERSION);
        }
    }
}
