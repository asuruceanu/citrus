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

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.net.ssl.*;
import org.citrusframework.distribution.config.ProtocolVersion;
import org.citrusframework.distribution.config.DistributionJson;

/** Supplies real TLS, browser sessions and pool credentials to distribution transport tests. */
public final class AuthenticatedTestCluster {
    private static final Map<String, AuthenticatedTestCluster> clusters = new ConcurrentHashMap<>();
    private static final Path certificate;
    private static final Path key;
    public static final SSLContext tls;
    public static final SSLContext serverTlsContext;
    public static final HttpClient http;
    static {
        try {
            Path dir = Files.createTempDirectory("ctd-test-tls");
            dir.toFile().deleteOnExit();
            String pass = UUID.randomUUID().toString();
            Path p12 = dir.resolve("keys.p12");
            var gen = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-storetype", "PKCS12", "-keystore",
                    p12.toString(), "-storepass", pass, "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1,DNS:localhost,DNS:host.docker.internal").start();
            if (gen.waitFor() != 0) throw new IllegalStateException("Test certificate generation failed");
            var store = KeyStore.getInstance(p12.toFile(),pass.toCharArray());
            Files.delete(p12);
            certificate = pem(dir, "CERTIFICATE", store.getCertificate("server").getEncoded());
            key = pem(dir, "PRIVATE KEY", store.getKey("server",pass.toCharArray()).getEncoded());
            var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            km.init(store, pass.toCharArray());
            serverTlsContext = SSLContext.getInstance("TLS");
            serverTlsContext.init(km.getKeyManagers(), null, null);
            var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tm.init(store);
            tls = SSLContext.getInstance("TLS");
            tls.init(null,tm.getTrustManagers(),null);
            http = HttpClient.newBuilder().sslContext(tls).build();
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }

    private static Path pem(Path dir, String name, byte[] bytes) throws Exception {
        Path file = Files.writeString(dir.resolve(name+".pem"),"-----BEGIN "+name+"-----\n"+
                Base64.getMimeEncoder(64,new byte[]{10}).encodeToString(bytes)+"\n-----END "+name+"-----\n");
        file.toFile().deleteOnExit();
        return file;
    }

    /** Writes the test coordinator's public certificate for clients running in a separate JVM. */
    public static void writeTrustStore(Path target) throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        try (var in = Files.newInputStream(certificate); var out = Files.newOutputStream(target)) {
            trust.setCertificateEntry("coordinator", CertificateFactory.getInstance("X.509").generateCertificate(in));
            trust.store(out, "changeit".toCharArray());
        }
    }

    public static DistributionCoordinatorConfig.Builder configuration() {
        return DistributionCoordinatorConfig.builder().tls(certificate,key);
    }

    private record Pair(String id,String secret) {}
    private static final Map<String,Pair> accounts = new ConcurrentHashMap<>();
    public final String bearer;
    public final String cookie;
    public final String csrf;
    public final String clientId;
    public final String clientSecret;
    public final DistributionCoordinatorServer server;
    private final Map<Map<String,String>, SessionCoordinator.CreatedAgentPool> workerPools = new HashMap<>();

    public static io.vertx.core.http.HttpServerOptions serverTls() {
        return new io.vertx.core.http.HttpServerOptions().setSsl(true).setKeyCertOptions(
                new io.vertx.core.net.PemKeyCertOptions().setCertPath(certificate.toString()).setKeyPath(key.toString()));
    }

    public static SessionCoordinator.CreatedAgentPool pool(DistributionCoordinatorServer server) {
        return pool(server,Map.of("jdk", Integer.toString(Runtime.version().feature()), "citrus.workspace.v1","true","citrus.workspace.jvm-layout.v1","true",
                "citrus.workspace.jvm-options.v1","true","citrus.workspace.quarkus.v1","true"));
    }

    public static SessionCoordinator.CreatedAgentPool pool(DistributionCoordinatorServer server,Map<String,String> capabilities) {
        return forUri(URI.create(server.baseUrl())).workerPool(capabilities);
    }

    private static SSLContext originalContext;
    private static int trustUsers;

    public static synchronized void trustTestCoordinator() throws java.security.NoSuchAlgorithmException {
        if (trustUsers++ == 0) {
            originalContext = SSLContext.getDefault();
            SSLContext.setDefault(tls);
        }
    }

    public static synchronized void restoreTrust() {
        if (--trustUsers == 0) {
            SSLContext.setDefault(originalContext);
            originalContext = null;
        }
    }

    public static HttpResponse<String> stage(String cache,String digest,byte[] content) throws Exception {
        declare(cache,List.of(digest));
        return http.send(ci(URI.create(cache+"/blobs/"+digest)).PUT(HttpRequest.BodyPublishers.ofByteArray(content)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    public String stagingCache() throws Exception {
        var response = http.send(ci(URI.create(server.baseUrl()+"/api/v1/sessions")).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"projectName\":\"Fixture inputs\"}")).build(),HttpResponse.BodyHandlers.ofString());
        return server.baseUrl()+"/api/v1/sessions/"+DistributionJson.mapper().readTree(response.body()).get("sessionId").asString()+"/cache";
    }


    public static AuthenticatedTestCluster start(DistributionCoordinatorServer server) throws Exception {
        server.start();
        var fixture = new AuthenticatedTestCluster(server);
        clusters.put(server.baseUrl(),fixture);
        return fixture;
    }

    private AuthenticatedTestCluster(DistributionCoordinatorServer server) throws Exception {
        this.server = server;
        var base = server.baseUrl();
        var init = send(base+"/api/setup/admin","application/json","{\"email\":\"fixture@example.org\",\"password\":\"Fixture-Admin-1234\"}");
        if (init.statusCode() != 200 && init.statusCode() != 409) throw new AssertionError("Setup HTTP "+init.statusCode());
        var login = send(base+"/api/authenticate","application/x-www-form-urlencoded","username=fixture%40example.org&password=Fixture-Admin-1234");
        cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";",2)[0];
        var account = http.send(HttpRequest.newBuilder(URI.create(base+"/api/account")).header("Cookie",cookie).build(),HttpResponse.BodyHandlers.ofString());
        csrf = DistributionJson.mapper().readTree(account.body()).get("csrfToken").asString();
        String owner = DistributionJson.mapper().readTree(account.body()).get("id").asString();
        if (init.statusCode() == 200) {
            var json = DistributionJson.mapper().readTree(init.body());
            accounts.put(owner,new Pair(json.get("clientId").asString(),json.get("clientSecret").asString()));
        }
        var pair = accounts.get(owner);
        clientId = pair.id();
        clientSecret = pair.secret();
        String basic = Base64.getEncoder().encodeToString((clientId+":"+clientSecret).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var exchange = http.send(HttpRequest.newBuilder(URI.create(base+"/token")).header("Authorization","Basic "+basic)
                .header("Content-Type","application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials")).build(),
                HttpResponse.BodyHandlers.ofString());
        bearer = DistributionJson.mapper().readTree(exchange.body()).get("access_token").asString();
    }

    private static HttpResponse<String> send(String url,String type,String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type",type)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }

    public static AuthenticatedTestCluster forUri(URI uri) {
        return Objects.requireNonNull(clusters.get(uri.getScheme().replace("ws","http")+"://"+uri.getAuthority()),"test server");
    }

    public static HttpRequest.Builder ci(URI uri) {
        return HttpRequest.newBuilder(uri).header("Authorization","Bearer "+forUri(uri).bearer)
                .header(ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT));
    }

    public static org.citrusframework.distribution.model.ArtifactRef artifact(int size) {
        return new org.citrusframework.distribution.model.ArtifactRef("test.jar",
                org.citrusframework.distribution.cache.ClasspathPackager.sha256Hex(new byte[size]),
                org.citrusframework.distribution.model.ArtifactKind.JAR,size);
    }

    public static HttpResponse<String> declare(String cache, List<String> digests) throws Exception {
        return http.send(ci(URI.create(cache+"/missing")).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(DistributionJson.toJson(Map.of("digests",digests)))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder admin(URI uri) {
        return HttpRequest.newBuilder(uri).header("Cookie",cookie).header("X-CSRF-Token",csrf);
    }

    public static HttpRequest.Builder request(URI uri) {
        return withoutProtocol(uri).header(ProtocolVersion.PROTOCOL_HEADER, Integer.toString(ProtocolVersion.CURRENT));
    }

    /** An administrator's request that names no protocol, unlike a build's. */
    static HttpRequest.Builder withoutProtocol(URI uri) { return forUri(uri).admin(uri); }

    public synchronized SessionCoordinator.CreatedAgentPool workerPool() {
        return workerPool(Map.of());
    }

    synchronized SessionCoordinator.CreatedAgentPool workerPool(Map<String,String> capabilities) {
        return workerPools.computeIfAbsent(capabilities,caps -> server.coordinator().createAgentPool(
                "Test workers "+workerPools.size(),caps,true,null));
    }
}
