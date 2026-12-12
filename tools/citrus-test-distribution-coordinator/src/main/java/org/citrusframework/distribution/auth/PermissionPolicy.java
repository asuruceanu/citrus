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

package org.citrusframework.distribution.auth;

import java.util.LinkedHashSet;
import java.util.Set;

/** Instance permissions are additive. Machine callers also have a caller-type and resource boundary. */
public final class PermissionPolicy {
    private PermissionPolicy() { }

    public static Set<String> grants(String role) {
        var grants = new LinkedHashSet<>(Set.of("runs.read", "runs.submit"));
        if ("MAINTAINER".equals(role) || "ADMIN".equals(role)) {
            grants.addAll(Set.of("runs.stop", "workers.manage", "pools.manage"));
        }
        if ("ADMIN".equals(role)) {
            grants.addAll(Set.of("workers.delete", "pools.delete", "pools.keys", "runs.delete", "users.manage", "providers.manage"));
        }
        return Set.copyOf(grants);
    }
}
