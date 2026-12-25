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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.citrusframework.distribution.store.JdbcAccountStore;
import org.citrusframework.distribution.store.JdbcBrowserSessionStore;
import org.citrusframework.distribution.store.JdbcCredentialStore;

/** CTD adaptation of FX Citrus Simulator AccountResource and bearer-token processing (5ab55399e). */
public final class ApiCredentialService {
    private final JdbcCredentialStore store;

    public ApiCredentialService(JdbcCredentialStore store) {
        this.store = store;
    }

    public Map<String, Object> exchange(String authorization, String grantType) {
        if (!"client_credentials".equals(grantType)) {
            throw new IllegalArgumentException("Unsupported grant type");
        }
        if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            throw new JdbcBrowserSessionStore.Unauthorized();
        }
        String pair;
        try {
            pair = new String(Base64.getDecoder().decode(authorization.substring(6)), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new JdbcBrowserSessionStore.Unauthorized();
        }
        int separator = pair.indexOf(':');
        if (separator < 1 || separator + 1 == pair.length() || pair.substring(separator + 1).getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new JdbcBrowserSessionStore.Unauthorized();
        }
        String bearer = SessionService.randomToken();
        long lifetime = store.exchange(pair.substring(0, separator), pair.substring(separator + 1), SessionService.digest(bearer), Duration.ofHours(4).toMillis());
        return Map.of("access_token", bearer, "token_type", "bearer", "expires_in", Duration.ofMillis(lifetime).toSeconds(), "scopes", "read write trust");
    }

    public JdbcCredentialStore.Identity resolve(String token) {
        return store.resolve(SessionService.digest(token));
    }

    public List<JdbcCredentialStore.Metadata> list(String owner) {
        return store.list(owner);
    }

    public Map<String, String> create(String owner, String name, String scope, Set<String> permissions, Instant deadline) {
        return secret(store.create(owner, name, scope, permissions, deadline));
    }

    public Map<String, String> rotate(String owner, String id) {
        return secret(store.rotate(owner, id));
    }

    public void revoke(String owner, String id) {
        store.revoke(owner, id);
    }

    private static Map<String, String> secret(JdbcAccountStore.Registration result) {
        return Map.of("clientId", result.clientId(), "clientSecret", result.clientSecret());
    }
}
