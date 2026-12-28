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

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import org.citrusframework.distribution.config.DistributionSettings;
import org.citrusframework.distribution.config.ProtocolVersion;

/**
 * Finds protocol classes of another version on the test classpath.
 * <p>
 * The Maven extension appends its jars after the module's own classpath. So a protocol jar that the project declares comes
 * first, and the launcher would run with it.
 */
final class ProtocolClasspathCheck {

    private static final String REMEDY = "Give every citrus-test-distribution* dependency of the project the version of the "
            + "extension.";
    /** Every version of the protocol jar has this class. */
    private static final String MARKER = DistributionSettings.class.getName().replace('.', '/') + ".class";

    private ProtocolClasspathCheck() {
    }

    /** @throws IllegalStateException if the loaded protocol classes belong to another version than this launcher */
    static void requireOwnVersion() {
        String foreign = foreignLocation();
        if (foreign != null) {
            throw new IllegalStateException("This build uses the classes of " + foreign
                    + ", which belong to another version of Test Distribution. " + REMEDY);
        }
    }

    private static String foreignLocation() {
        String settings = locationOf(DistributionSettings.class);
        try {
            // The compiler copied the constant into this class, so it is the launcher's number. The method runs from the
            // loaded jar and compares it with the number of that jar.
            if (!ProtocolVersion.matches(ProtocolVersion.CURRENT)) {
                return locationOf(ProtocolVersion.class);
            }
            // A jar from before the numbers lacks that class. It then comes from another jar than the rest.
            return locationOf(ProtocolVersion.class).equals(settings) ? null : settings;
        } catch (LinkageError e) {
            return settings;
        }
    }

    private static String locationOf(Class<?> type) {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            return "an unknown location";
        }
        try {
            return Path.of(source.getLocation().toURI()).toString();
        } catch (URISyntaxException | IllegalArgumentException | FileSystemNotFoundException e) {
            return source.getLocation().toString();
        }
    }

    /**
     * A message if {@code classLoader} has protocol classes with different content. They can have the same number, so the
     * launcher may work with them, but not in every case. Equal copies are normal: the project may declare the version of
     * the extension.
     */
    static List<String> conflicts(ClassLoader classLoader) {
        if (classLoader == null) {
            return List.of();
        }
        Set<String> locations = JacksonClasspathCheck.locations(classLoader, MARKER);
        if (locations.size() < 2) {
            return List.of();
        }
        Set<Map<String, Long>> contents = new HashSet<>();
        List<String> paths = locations.stream().map(ProtocolClasspathCheck::pathOf).toList();
        try {
            for (String path : paths) {
                contents.add(classesIn(Path.of(path)));
            }
        } catch (IOException | IllegalArgumentException e) {
            // This is only a warning, so a jar that cannot be compared must not stop the build.
            return List.of();
        }
        return contents.size() < 2 ? List.of() : List.of("citrus-test-distribution-protocol is on the test classpath "
                + "with different contents, the first one is used: " + String.join(", ", paths) + ". " + REMEDY);
    }

    private static String pathOf(String location) {
        String file = location.startsWith("jar:") ? location.substring("jar:".length()) : location;
        try {
            return Path.of(URI.create(file)).toString();
        } catch (IllegalArgumentException | FileSystemNotFoundException e) {
            return file;
        }
    }

    /** The checksum of every class. Unlike the checksum of the jar, it does not depend on when the jar was built. */
    private static Map<String, Long> classesIn(Path location) throws IOException {
        Map<String, Long> classes = new HashMap<>();
        if (Files.isDirectory(location)) {
            try (Stream<Path> files = Files.walk(location)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                    CRC32 checksum = new CRC32();
                    checksum.update(Files.readAllBytes(file));
                    classes.put(location.relativize(file).toString().replace('\\', '/'), checksum.getValue());
                }
            }
            return classes;
        }
        try (JarFile jar = new JarFile(location.toFile())) {
            jar.stream().filter(entry -> entry.getName().endsWith(".class"))
                    .forEach(entry -> classes.put(entry.getName(), entry.getCrc()));
        }
        return classes;
    }
}
