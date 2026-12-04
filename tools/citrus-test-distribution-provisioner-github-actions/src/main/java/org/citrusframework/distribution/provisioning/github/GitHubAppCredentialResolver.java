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

package org.citrusframework.distribution.provisioning.github;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.citrusframework.distribution.provisioning.WorkerProvisioner.CheckStage;

import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import static org.citrusframework.distribution.provisioning.github.GitHubActionsClient.JSON;

/** Reads the private mount on each exchange so a key can rotate under its existing alias. */
final class GitHubAppCredentialResolver {
    private final Path catalogue;
    private final GitHubActionsClient api;

    GitHubAppCredentialResolver(Path catalogue, GitHubActionsClient api) {
        this.catalogue = catalogue;
        this.api = api;
    }

    record Access(String token, long repositoryId, boolean canCancel) {
        @Override public String toString() { return "GitHub installation access"; }
    }

    static final class GrantError extends IOException {
        GrantError(String message) { super(message); }
    }

    Access resolve(Map<String, String> settings) throws IOException {
        return resolve(settings, stage -> {});
    }

    Access resolve(Map<String, String> settings, Consumer<CheckStage> start) throws IOException {
        return resolve(settings, start, true, true);
    }

    Access observe(Map<String, String> settings, boolean cancel) throws IOException {
        return resolve(settings, stage -> {}, false, cancel);
    }

    private Access resolve(Map<String, String> settings, Consumer<CheckStage> start, boolean requireWrite,
                           boolean preferWrite) throws IOException {
        start.accept(CheckStage.CREDENTIAL_REFERENCE);
        String alias = settings.get("credentialRef");
        if (catalogue == null || alias == null || !alias.matches("[a-zA-Z0-9_-]{1,80}")) {
            throw new IOException("Credential reference unavailable");
        }
        var entry = JSON.readTree(Files.readString(catalogue)).path(alias);
        long app = entry.path("appId").asLong(0);
        long installation = entry.path("installationId").asLong(0);
        if (app <= 0 || installation <= 0) throw new IOException("Credential reference unavailable");
        Path root = catalogue.toRealPath().getParent();
        Path key = root.resolve(entry.path("signingKey").asString("")).toRealPath();
        if (!key.startsWith(root) || key.equals(root)) throw new IOException("Invalid signing key reference");
        start.accept(CheckStage.AUTHENTICATION);
        String jwt = sign(app, key);
        String repo = settings.get("repository");
        var actual = api.call("GET", "/repos/" + repo + "/installation", jwt, null).require(200);
        if (actual.path("id").asLong(0) != installation) throw new IOException("Repository installation does not match");
        start.accept(CheckStage.EXECUTION_PERMISSION);
        String grant = actual.path("permissions").path("actions").asString("");
        if (grant.isEmpty()) throw new GrantError("Actions write grant unverified");
        if (!"write".equals(grant) && (requireWrite || !"read".equals(grant))) throw new GrantError("Actions write permission required");
        String requested = preferWrite && "write".equals(grant) ? "write" : "read";
        var exchange = api.call("POST", "/app/installations/" + installation + "/access_tokens", jwt,
                Map.of("repositories", List.of(repo.substring(repo.indexOf('/') + 1)), "permissions", Map.of("actions", requested)))
                .require(201);
        String effective = exchange.path("permissions").path("actions").asString("");
        if (!"write".equals(effective) && !("read".equals(requested) && "read".equals(effective))) {
            throw new GrantError("Effective Actions write grant unverified");
        }
        String token = exchange.path("token").asString("");
        if (token.isBlank()) throw new IOException("Installation token unavailable");
        start.accept(CheckStage.DESTINATION);
        var target = api.call("GET", "/repos/" + repo, token, null).require(200);
        long id = target.path("id").asLong(0);
        if (id <= 0 || !repo.equalsIgnoreCase(target.path("full_name").asString(""))
                || !Long.toString(id).equals(settings.getOrDefault("repositoryId", Long.toString(id)))) {
            throw new IOException("Repository identity mismatch");
        }
        return new Access(token, id, "write".equals(requested) && "write".equals(effective));
    }

    private static String sign(long app, Path key) throws IOException {
        try (var parser = new PEMParser(Files.newBufferedReader(key))) {
            var pem = parser.readObject();
            var converter = new JcaPEMKeyConverter();
            PrivateKey privateKey = pem instanceof PEMKeyPair pair ? converter.getPrivateKey(pair.getPrivateKeyInfo())
                    : converter.getPrivateKey((PrivateKeyInfo) pem);
            var encoder = Base64.getUrlEncoder().withoutPadding();
            long now = Instant.now().getEpochSecond();
            String data = encoder.encodeToString(JSON.writeValueAsBytes(Map.of("alg", "RS256", "typ", "JWT"))) + "."
                    + encoder.encodeToString(JSON.writeValueAsBytes(Map.of("iss", Long.toString(app), "iat", now - 60, "exp", now + 480)));
            var signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(privateKey);
            signer.update(data.getBytes(StandardCharsets.US_ASCII));
            return data + "." + encoder.encodeToString(signer.sign());
        } catch (Exception invalidKey) {
            throw new IOException("Signing key unavailable");
        }
    }
}
