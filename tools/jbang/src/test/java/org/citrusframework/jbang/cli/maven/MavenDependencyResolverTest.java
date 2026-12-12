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

package org.citrusframework.jbang.cli.maven;

import org.citrusframework.CitrusVersion;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import static org.citrusframework.jbang.cli.CitrusJBangMain.Settings.getCamelVersion;

@Isolated("Temporarily overrides the Camel version used by other JBang tests")
public class MavenDependencyResolverTest {

    private static final String CAMEL_VERSION_PROPERTY = "citrus.camel.jbang.version";

    @Test
    public void shouldResolveCamelVersionPlaceholder() {
        String gav = "org.apache.camel:camel-aws2-s3:${camel.version}";
        String resolved = MavenDependencyResolver.resolveGavPlaceholders(gav);
        Assertions.assertEquals("org.apache.camel:camel-aws2-s3:" + getCamelVersion(), resolved);
    }

    @Test
    public void shouldResolveCamelVersionPlaceholderWithCustomVersion() {
        String customVersion = "999.0.0-test";
        String previousVersion = System.setProperty(CAMEL_VERSION_PROPERTY, customVersion);
        try {
            String gav = "org.apache.camel:camel-kafka:${camel.version}";
            String resolved = MavenDependencyResolver.resolveGavPlaceholders(gav);
            Assertions.assertEquals("org.apache.camel:camel-kafka:" + customVersion, resolved);
        } finally {
            if (previousVersion == null) {
                System.clearProperty(CAMEL_VERSION_PROPERTY);
            } else {
                System.setProperty(CAMEL_VERSION_PROPERTY, previousVersion);
            }
        }
    }

    @Test
    public void shouldKeepGavWithoutPlaceholders() {
        String gav = "org.apache.camel:camel-aws2-s3:999-SNAPSHOT";
        String resolved = MavenDependencyResolver.resolveGavPlaceholders(gav);
        Assertions.assertEquals("org.apache.camel:camel-aws2-s3:999-SNAPSHOT", resolved);
    }

    @Test
    public void shouldHandleNullGav() {
        Assertions.assertNull(MavenDependencyResolver.resolveGavPlaceholders(null));
    }

    @Test
    public void shouldHandleEmptyGav() {
        Assertions.assertEquals("", MavenDependencyResolver.resolveGavPlaceholders(""));
    }

    @Test
    public void shouldResolveCitrusVersionPlaceholder() {
        String gav = "org.citrusframework:citrus-http:${citrus.version}";
        String resolved = MavenDependencyResolver.resolveGavPlaceholders(gav);
        Assertions.assertEquals("org.citrusframework:citrus-http:" + CitrusVersion.version(), resolved);
    }

    @Test
    public void shouldResolveBothPlaceholders() {
        String gav = "org.apache.camel:camel-kafka:${camel.version}";
        String gav2 = "org.citrusframework:citrus-http:${citrus.version}";

        Assertions.assertEquals("org.apache.camel:camel-kafka:" + getCamelVersion(), MavenDependencyResolver.resolveGavPlaceholders(gav));
        Assertions.assertEquals("org.citrusframework:citrus-http:" + CitrusVersion.version(), MavenDependencyResolver.resolveGavPlaceholders(gav2));
    }

    @Test
    public void shouldKeepUnknownPlaceholders() {
        String gav = "com.example:my-lib:${some.other.version}";
        String resolved = MavenDependencyResolver.resolveGavPlaceholders(gav);
        Assertions.assertEquals("com.example:my-lib:${some.other.version}", resolved);
    }
}
