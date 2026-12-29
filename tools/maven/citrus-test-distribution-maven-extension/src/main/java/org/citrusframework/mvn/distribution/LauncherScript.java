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

package org.citrusframework.mvn.distribution;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * Recognizes an Ant script that only builds a launcher JAR from the module's libraries. Such a script needs no test
 * results, so it may run before the tests end. Anything it does not know makes the script unsuitable.
 */
final class LauncherScript {

    private static final Set<String> TASKS = Set.of("delete", "manifestclasspath", "jar");
    private static final Set<String> NESTED =
            Set.of("classpath", "pathelement", "fileset", "manifest", "attribute");
    /** Attributes that name no file outside the folder given beside them. */
    private static final Map<String, Set<String>> HARMLESS_ATTRIBUTES = Map.of(
            "manifestclasspath", Set.of("property"),
            "fileset", Set.of("includes", "excludes"),
            "jar", Set.of("whenmanifestonly"),
            "attribute", Set.of("name", "value"));

    private LauncherScript() {
    }

    static boolean usesOnlyJars(Xpp3Dom configuration, Path buildDirectory, Set<Path> libraryFolders) {
        Xpp3Dom target = configuration == null ? null : configuration.getChild("target");
        if (target == null || target.getChildCount() == 0) {
            return false;
        }
        for (Xpp3Dom task : target.getChildren()) {
            if (!TASKS.contains(task.getName()) || !isKnown(task, buildDirectory, libraryFolders)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isKnown(Xpp3Dom element, Path buildDirectory, Set<Path> libraryFolders) {
        Set<String> harmless = HARMLESS_ATTRIBUTES.getOrDefault(element.getName(), Set.of());
        for (String attribute : element.getAttributeNames()) {
            if (!harmless.contains(attribute)
                    && !isJarOrLibrary(element.getAttribute(attribute), buildDirectory, libraryFolders)) {
                return false;
            }
        }
        for (Xpp3Dom child : element.getChildren()) {
            if (!NESTED.contains(child.getName()) || !isKnown(child, buildDirectory, libraryFolders)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isJarOrLibrary(String value, Path buildDirectory, Set<Path> libraryFolders) {
        Path path = Path.of(value).normalize();
        return libraryFolders.stream().anyMatch(path::startsWith)
                || buildDirectory.equals(path.getParent()) && value.endsWith(".jar");
    }
}
