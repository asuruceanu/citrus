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

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.citrusframework.distribution.store.JdbcProviderStore;

/** AES-256-GCM wire format ported from the simulator's ConfigurationEncryptionServiceImpl, revision 5ab55399e. */
public final class ProviderSettingsService {
    public record Patch(Boolean enabled, String clientId, String clientSecret, Boolean clearSecret, List<String> allowedOrganizations) {
        @Override public String toString() { return "Provider settings update"; }
    }
    public record PublicSettings(boolean enabled, String clientId, boolean secretConfigured, List<String> allowedOrganizations,
                                 String callbackUrl, boolean available, String status) { }

    private final JdbcProviderStore store;
    private final SecretKeySpec key;
    private final Supplier<String> origin;

    public ProviderSettingsService(JdbcProviderStore store, String encodedKey, Supplier<String> origin) {
        this.store = store;
        this.origin = origin;
        byte[] bytes = null;
        if (encodedKey != null && encodedKey.startsWith("base64:")) {
            try {
                bytes = Base64.getDecoder().decode(encodedKey.substring(7));
            } catch (IllegalArgumentException ignored) {
                // Invalid keys disable GitHub without preventing password sign-in.
            }
        }
        this.key = bytes != null && bytes.length == 32 ? new SecretKeySpec(bytes, "AES") : null;
    }

    public String callback() {
        try {
            URI value = URI.create(origin.get());
            boolean loopback = "localhost".equals(value.getHost()) || "127.0.0.1".equals(value.getHost()) || "[::1]".equals(value.getHost());
            if (value.getHost() == null || value.getUserInfo() != null || value.getQuery() != null || value.getFragment() != null
                    || !(value.getPath().isEmpty() || value.getPath().equals("/"))
                    || !("https".equals(value.getScheme()) || loopback && "http".equals(value.getScheme()))) {
                return null;
            }
            return value.resolve("/login/oauth2/code/github").toString();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public PublicSettings read() {
        return publicSettings(store.read());
    }

    public PublicSettings save(String actor, Patch patch) {
        return publicSettings(store.save(actor, old -> {
            boolean enabled = patch.enabled() == null ? old.enabled() : patch.enabled();
            String client = patch.clientId() == null ? old.clientId() : patch.clientId().strip();
            if (client != null && client.length() > 255) {
                throw new InvalidAccountField("clientId", "Use 255 characters or fewer for the client ID.");
            }
            if (patch.clientSecret() != null && !patch.clientSecret().isEmpty() && patch.clientSecret().isBlank()) {
                throw new InvalidAccountField("clientSecret", "Enter a client secret or leave the field empty.");
            }
            String encrypted = old.encryptedSecret();
            if (Boolean.TRUE.equals(patch.clearSecret())) {
                if (enabled || patch.clientSecret() != null && !patch.clientSecret().isBlank()) {
                    throw new IllegalArgumentException("Disable GitHub before clearing the secret");
                }
                encrypted = null;
            } else if (patch.clientSecret() != null && !patch.clientSecret().isBlank()) {
                if (patch.clientSecret().getBytes(StandardCharsets.UTF_8).length > 3038) {
                    // 4096 storage characters include ENC(), Base64, the 12-byte IV and the 16-byte tag.
                    throw new InvalidAccountField("clientSecret", "The client secret is too long.");
                }
                encrypted = encrypt(patch.clientSecret());
            }
            if (patch.allowedOrganizations() != null && patch.allowedOrganizations().stream()
                    .anyMatch(org -> org == null || org.isBlank() || org.strip().codePoints()
                            .anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '/' || c == '@' || c == ','))) {
                throw new InvalidAccountField("allowedOrganizations", "Enter each organization by name.");
            }
            var orgs = patch.allowedOrganizations() == null ? old.organizations() : patch.allowedOrganizations().stream()
                    .map(String::strip).filter(org -> !org.isEmpty()).distinct().toList();
            var next = new JdbcProviderStore.Settings(enabled, old.generation() + 1, client, encrypted, orgs);
            if (enabled && !publicSettings(next).available()) {
                if (client == null || client.isBlank()) throw new InvalidAccountField("clientId", "Enter the GitHub OAuth app client ID.");
                if (encrypted == null || decrypt(encrypted) == null) throw new InvalidAccountField("clientSecret", "Enter a usable GitHub OAuth app client secret.");
                throw new InvalidAccountField("enabled", "Configure the coordinator public origin before enabling GitHub.");
            }
            return next;
        }));
    }

    private PublicSettings publicSettings(JdbcProviderStore.Settings config) {
        boolean configured = config.encryptedSecret() != null;
        boolean usable = configured && decrypt(config.encryptedSecret()) != null;
        boolean available = config.enabled() && usable && config.clientId() != null && !config.clientId().isBlank() && callback() != null;
        String status = key == null ? "Configure a base64: coordinator encryption key with 32 bytes."
                : configured && !usable ? "Replace the saved client secret using the current encryption key." : "";
        return new PublicSettings(config.enabled(), config.clientId(), configured, config.organizations(), callback(), available, status);
    }

    private String encrypt(String secret) {
        if (key == null) {
            throw new InvalidAccountField("clientSecret", "Configure the coordinator encryption key before saving a client secret.");
        }
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] encrypted = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            byte[] combined = ByteBuffer.allocate(12 + encrypted.length).put(iv).put(encrypted).array();
            return "ENC(" + Base64.getEncoder().encodeToString(combined) + ")";
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not encrypt provider secret", e);
        }
    }

    String decrypt(String encrypted) {
        if (key == null || encrypted == null || !encrypted.startsWith("ENC(") || !encrypted.endsWith(")")) {
            return null;
        }
        try {
            byte[] data = Base64.getDecoder().decode(encrypted.substring(4, encrypted.length() - 1));
            if (data.length < 28) {
                return null;
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, 12));
            return new String(cipher.doFinal(data, 12, data.length - 12), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }
}
