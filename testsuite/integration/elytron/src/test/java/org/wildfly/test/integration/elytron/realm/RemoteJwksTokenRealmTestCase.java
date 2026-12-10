/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm;

import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static jakarta.servlet.http.HttpServletResponse.SC_UNAUTHORIZED;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.security.auth.x500.X500Principal;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.arquillian.api.ServerSetupTask;
import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.arquillian.setup.SnapshotServerSetupTask;
import org.jboss.as.network.NetworkUtils;
import org.jboss.as.test.integration.security.common.AbstractSystemPropertiesServerSetupTask;
import org.jboss.as.test.integration.security.common.CoreUtils;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.security.x500.GeneralName;
import org.wildfly.security.x500.cert.SelfSignedX509CertificateAndSigningKey;
import org.wildfly.security.x500.cert.SubjectAlternativeNamesExtension;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.CredentialReference;
import org.wildfly.test.security.common.elytron.SimpleClientSslContext;
import org.wildfly.test.security.common.elytron.SimpleKeyStore;
import org.wildfly.test.security.common.elytron.SimpleTrustManager;
import org.wildfly.test.security.common.elytron.TokenRealm;

/**
 * Remote JWT verification keys fetched over HTTPS by the installed token-realm validator.
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        SnapshotServerSetupTask.class,
        RemoteJwksTokenRealmTestCase.EndpointSetupTask.class,
        RemoteJwksTokenRealmTestCase.AllowedJkuSetupTask.class,
        RemoteJwksTokenRealmTestCase.ElytronSetupTask.class
})
public class RemoteJwksTokenRealmTestCase {

    private static final String NAME = "remote-jwks-token-realm";
    private static final String PRINCIPAL = "remote-user@wildfly.org";
    private static final String PASSWORD = "test-password";
    private static final String FIRST_KEY_ID = "first-remote-signer";
    private static final String SECOND_KEY_ID = "second-remote-signer";
    private static final List<String> ENDPOINTS = List.of("keys", "unknown", "mismatch");
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final JwksEndpoint ENDPOINT = new JwksEndpoint();

    @Deployment
    public static WebArchive deployment() {
        return SignedJwtTokenRealmTestCase.deployment(NAME);
    }

    @Test
    public void testRemoteKeys(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "keys");
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("keys", SECOND_KEY_ID, ENDPOINT.secondKeys), SC_OK));
    }

    @Test
    public void testUnknownRemoteKeyId(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "unknown");
        // Change only kid: the signature still uses the first published key.
        makeCallWithTokenAuthn(principalUrl, ENDPOINT.token("unknown", "unknown-signer", ENDPOINT.firstKeys), SC_UNAUTHORIZED);
    }

    @Test
    public void testRemoteKeyMismatch(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "mismatch");
        // Both keys are published, but the second key cannot sign for the first key's ID.
        makeCallWithTokenAuthn(principalUrl, ENDPOINT.token("mismatch", FIRST_KEY_ID, ENDPOINT.secondKeys), SC_UNAUTHORIZED);
    }

    private static void assertRemotePrincipal(URL principalUrl, String path) throws Exception {
        assertEquals("Each case must start with an unfetched endpoint", 0, ENDPOINT.requests.get(path).get());
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys), SC_OK));
        assertTrue("The configured HTTPS JWKS endpoint was never contacted", ENDPOINT.requests.get(path).get() > 0);
        assertEquals("JWKS must be fetched using GET", 0, ENDPOINT.nonGetRequests.get());
    }

    static class EndpointSetupTask implements ServerSetupTask {
        @Override
        public void setup(ManagementClient managementClient, String containerId) throws Exception {
            try {
                ENDPOINT.start(CoreUtils.stripSquareBrackets(managementClient.getMgmtAddress()));
            } catch (Exception | Error e) {
                try {
                    ENDPOINT.stop();
                } catch (Exception cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                }
                throw e;
            }
        }

        @Override
        public void tearDown(ManagementClient managementClient, String containerId) throws Exception {
            ENDPOINT.stop();
        }
    }

    static class AllowedJkuSetupTask extends AbstractSystemPropertiesServerSetupTask {
        @Override
        protected SystemProperty[] getSystemProperties() {
            return new SystemProperty[] { new DefaultSystemProperty("wildfly.elytron.jwt.allowed.jku.values." + NAME,
                    String.join(" ", ENDPOINTS.stream().map(ENDPOINT::url).toList())) };
        }
    }

    static class ElytronSetupTask extends AbstractElytronSetupTask {
        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();
            elements.add(SimpleKeyStore.builder().withName(NAME)
                    .withPath(org.wildfly.test.security.common.elytron.Path.builder()
                            .withPath(ENDPOINT.directory.resolve("trust.p12").toString()).build())
                    .withCredentialReference(CredentialReference.builder().withClearText(PASSWORD).build())
                    .withType("PKCS12").withRequired(true).build());
            elements.add(SimpleTrustManager.builder().withName(NAME).withKeyStore(NAME).build());
            elements.add(SimpleClientSslContext.builder().withName(NAME).withTrustManager(NAME).build());
            elements.add(TokenRealm.builder(NAME)
                    .withJwt(TokenRealm.jwtBuilder().withClientSslContext(NAME)
                            .withIssuer(SignedJwtTokenRealmTestCase.ISSUER)
                            .withAudience(SignedJwtTokenRealmTestCase.AUDIENCE).build())
                    .build());
            SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, NAME);
            return elements.toArray(new ConfigurableElement[0]);
        }
    }

    private static final class JwksEndpoint {
        private final Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();
        private final AtomicInteger nonGetRequests = new AtomicInteger();
        private Path directory;
        private String host;
        private HttpsServer server;
        private ExecutorService executor;
        private KeyPair firstKeys;
        private KeyPair secondKeys;
        private long expiresAt;

        private void start(String host) throws Exception {
            this.host = host;
            requests.clear();
            nonGetRequests.set(0);
            directory = Files.createTempDirectory(Path.of("target"), NAME + "-").toAbsolutePath();
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            firstKeys = generator.generateKeyPair();
            secondKeys = generator.generateKeyPair();
            expiresAt = Instant.now().getEpochSecond() + 3600;
            ZonedDateTime now = ZonedDateTime.now();
            SelfSignedX509CertificateAndSigningKey identity = SelfSignedX509CertificateAndSigningKey.builder()
                    .setDn(new X500Principal("CN=JWKS test endpoint"))
                    .setKeyAlgorithmName("RSA").setKeySize(2048).setSignatureAlgorithmName("SHA256withRSA")
                    .setNotValidBefore(now.minusDays(1)).setNotValidAfter(now.plusDays(30))
                    .addExtension(new SubjectAlternativeNamesExtension(false, List.of(new GeneralName.IPAddress(host))))
                    .build();
            X509Certificate certificate = identity.getSelfSignedCertificate();
            KeyStore trust = KeyStore.getInstance("PKCS12");
            trust.load(null, null);
            trust.setCertificateEntry("jwks-server", certificate);
            try (var out = Files.newOutputStream(directory.resolve("trust.p12"))) {
                trust.store(out, PASSWORD.toCharArray());
            }
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(null, null);
            keys.setKeyEntry("jwks-server", identity.getSigningKey(), PASSWORD.toCharArray(), new X509Certificate[] { certificate });
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keys, PASSWORD.toCharArray());
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(keyManagers.getKeyManagers(), null, null);
            server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName(host), 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(ssl));
            executor = Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, NAME + "-https");
                thread.setDaemon(true);
                return thread;
            });
            server.setExecutor(executor);
            byte[] response = ("{\"keys\":[" + jwk(FIRST_KEY_ID, firstKeys) + "," + jwk(SECOND_KEY_ID, secondKeys) + "]}")
                    .getBytes(StandardCharsets.UTF_8);
            for (String path : ENDPOINTS) {
                AtomicInteger count = new AtomicInteger();
                requests.put(path, count);
                server.createContext("/" + path, exchange -> {
                    try (exchange) {
                        count.incrementAndGet();
                        if (!"GET".equals(exchange.getRequestMethod())) {
                            nonGetRequests.incrementAndGet();
                        }
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(SC_OK, response.length);
                        exchange.getResponseBody().write(response);
                    }
                });
            }
            server.start();
        }

        private String url(String path) {
            return "https://" + NetworkUtils.formatPossibleIpv6Address(host) + ":" + server.getAddress().getPort() + "/" + path;
        }

        private String token(String path, String keyId, KeyPair signer) throws Exception {
            String header = "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + keyId + "\",\"jku\":\"" + url(path) + "\"}";
            String claims = "{\"username\":\"" + PRINCIPAL + "\",\"iss\":\"" + SignedJwtTokenRealmTestCase.ISSUER
                    + "\",\"aud\":\"" + SignedJwtTokenRealmTestCase.AUDIENCE + "\",\"exp\":" + expiresAt
                    + ",\"groups\":[\"userA\"]}";
            String input = BASE64_URL.encodeToString(header.getBytes(StandardCharsets.UTF_8)) + "."
                    + BASE64_URL.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(signer.getPrivate());
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + BASE64_URL.encodeToString(signature.sign());
        }

        private static String jwk(String id, KeyPair keys) {
            RSAPublicKey key = (RSAPublicKey) keys.getPublic();
            return "{\"kty\":\"RSA\",\"kid\":\"" + id + "\",\"n\":\"" + unsigned(key.getModulus())
                    + "\",\"e\":\"" + unsigned(key.getPublicExponent()) + "\"}";
        }

        private static String unsigned(BigInteger value) {
            byte[] bytes = value.toByteArray();
            return BASE64_URL.encodeToString(bytes[0] == 0 ? java.util.Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
        }

        private void stop() throws Exception {
            try {
                if (server != null) {
                    server.stop(0);
                    server = null;
                }
                if (executor != null) {
                    executor.shutdownNow();
                    executor = null;
                }
            } finally {
                firstKeys = null;
                secondKeys = null;
                if (directory != null) {
                    Files.deleteIfExists(directory.resolve("trust.p12"));
                    Files.deleteIfExists(directory);
                    directory = null;
                }
            }
        }
    }
}
