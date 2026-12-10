/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static jakarta.servlet.http.HttpServletResponse.SC_SERVICE_UNAVAILABLE;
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
import java.util.LinkedHashMap;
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
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.OperateOnDeployment;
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
    private static final String COMBINED_REALM = NAME + "-combined";
    private static final String NO_ALLOWLIST_REALM = NAME + "-no-allowlist";
    private static final String ANY_HOSTNAME_REALM = NAME + "-any-hostname";
    private static final String PRINCIPAL = "remote-user@wildfly.org";
    private static final String PASSWORD = "test-password";
    private static final String FIRST_KEY_ID = "first-remote-signer";
    private static final String SECOND_KEY_ID = "second-remote-signer";
    private static final String LOCAL_ONLY_KEY_ID = "local-only-signer";
    private static final List<String> ALLOWED_ENDPOINTS = List.of("keys", "unknown", "mismatch", "selection",
            "fallback", "allowlist-control", "no-allowlist", "tls-control-untrusted", "tls-control-hostname",
            "tls-control-any", "tls-control-any-untrusted", "untrusted-default", "untrusted-any",
            "hostname-default", "hostname-any", "unavailable-control", "unavailable",
            "http-error-control", "http-error", "malformed-control", "malformed",
            "cache-reuse", "unknown-bound");
    private static final List<String> REJECTED_ENDPOINTS = List.of("unlisted");
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final JwksEndpoint ENDPOINT = new JwksEndpoint();

    @Deployment(name = NAME)
    public static WebArchive deployment() {
        return SignedJwtTokenRealmTestCase.deployment(NAME);
    }

    @Deployment(name = COMBINED_REALM)
    public static WebArchive combinedDeployment() {
        return SignedJwtTokenRealmTestCase.deployment(COMBINED_REALM);
    }

    @Deployment(name = NO_ALLOWLIST_REALM)
    public static WebArchive noAllowlistDeployment() {
        return SignedJwtTokenRealmTestCase.deployment(NO_ALLOWLIST_REALM);
    }

    @Deployment(name = ANY_HOSTNAME_REALM)
    public static WebArchive anyHostnameDeployment() {
        return SignedJwtTokenRealmTestCase.deployment(ANY_HOSTNAME_REALM);
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testRemoteKeys(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "keys");
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("keys", SECOND_KEY_ID, ENDPOINT.secondKeys), SC_OK));
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testUnknownRemoteKeyId(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "unknown");
        // Change only kid: the signature still uses the first published key.
        makeCallWithTokenAuthn(principalUrl, ENDPOINT.token("unknown", "unknown-signer", ENDPOINT.firstKeys), SC_UNAUTHORIZED);
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testRemoteKeyMismatch(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "mismatch");
        // Both keys are published, but the second key cannot sign for the first key's ID.
        makeCallWithTokenAuthn(principalUrl, ENDPOINT.token("mismatch", FIRST_KEY_ID, ENDPOINT.secondKeys), SC_UNAUTHORIZED);
    }

    @Test
    @OperateOnDeployment(COMBINED_REALM)
    public void testKeySourceSelection(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, null, ENDPOINT.defaultKeys), SC_OK));
        // Without kid, even a jku header must leave the default key selected.
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("selection", null, ENDPOINT.defaultKeys), SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, FIRST_KEY_ID, ENDPOINT.localKeys), SC_OK));
        assertEquals("Default and map selection must not fetch remote keys", 0, ENDPOINT.requests.get("selection").get());
        // The same kid exists in the map with a different key: jku must select the remote key.
        assertRemotePrincipal(principalUrl, "selection");
    }

    @Test
    @OperateOnDeployment(COMBINED_REALM)
    public void testNoFallbackAfterSelectionFailure(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, null, ENDPOINT.defaultKeys), SC_OK));
        // Adding an unknown kid must not fall back to the otherwise valid default key.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, "unknown-signer", ENDPOINT.defaultKeys), SC_UNAUTHORIZED);
        // A known kid must also prevent use of the default key when its signature does not match.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, FIRST_KEY_ID, ENDPOINT.defaultKeys), SC_UNAUTHORIZED);

        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, LOCAL_ONLY_KEY_ID, ENDPOINT.localKeys), SC_OK));
        assertEquals("Local selection must not fetch remote keys", 0, ENDPOINT.requests.get("fallback").get());
        // Adding jku selects a set without this ID; the matching local key must not be used.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("fallback", LOCAL_ONLY_KEY_ID, ENDPOINT.localKeys), SC_UNAUTHORIZED);
        assertTrue("The allowed remote source must be consulted", ENDPOINT.requests.get("fallback").get() > 0);

        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("fallback", FIRST_KEY_ID, ENDPOINT.firstKeys), SC_OK));
        // The selected remote key exists, but neither the local map key nor the default key may replace it.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("fallback", FIRST_KEY_ID, ENDPOINT.localKeys), SC_UNAUTHORIZED);
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("fallback", FIRST_KEY_ID, ENDPOINT.defaultKeys), SC_UNAUTHORIZED);
        assertEquals("JWKS must be fetched using GET", 0, ENDPOINT.nonGetRequests.get());
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testUnlistedJku(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "allowlist-control");
        // Only jku changes; the unlisted endpoint serves the same valid key set.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("unlisted", FIRST_KEY_ID, ENDPOINT.firstKeys), SC_UNAUTHORIZED);
        assertEquals("An unlisted URL must never be contacted", 0, ENDPOINT.requests.get("unlisted").get());
    }

    @Test
    @OperateOnDeployment(NO_ALLOWLIST_REALM)
    public void testAbsentJkuAllowlist(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, FIRST_KEY_ID, ENDPOINT.localKeys), SC_OK));
        // Only jku changes. This endpoint publishes the same key as the local map.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("no-allowlist", FIRST_KEY_ID, ENDPOINT.localKeys), SC_UNAUTHORIZED);
        assertEquals("An absent allowlist must prevent endpoint contact", 0, ENDPOINT.requests.get("no-allowlist").get());
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testUntrustedCertificate(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "tls-control-untrusted");
        assertTlsRejected(principalUrl, "untrusted-default");
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testHostnameMismatch(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "tls-control-hostname");
        assertTlsRejected(principalUrl, "hostname-default");
    }

    @Test
    @OperateOnDeployment(ANY_HOSTNAME_REALM)
    public void testAnyHostnamePolicy(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "tls-control-any");
        // The certificate is trusted but has only an unrelated DNS SAN, rather than the endpoint's IP SAN.
        assertRemotePrincipal(principalUrl, "hostname-any");
    }

    @Test
    @OperateOnDeployment(ANY_HOSTNAME_REALM)
    public void testAnyHostnamePolicyRetainsTrust(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "tls-control-any-untrusted");
        assertTlsRejected(principalUrl, "untrusted-any");
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testUnavailableEndpoint(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "unavailable-control");
        String token = ENDPOINT.token("unavailable", FIRST_KEY_ID, ENDPOINT.firstKeys);
        // Stop a known working listener; the new path has no cached keys to mask its unavailability.
        ENDPOINT.servers.remove("unavailable").stop(0);
        makeCallWithTokenAuthn(principalUrl, token, SC_UNAUTHORIZED);
        assertEquals("The stopped listener must receive no HTTP request", 0, ENDPOINT.requests.get("unavailable").get());
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testHttpErrorAndRecovery(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "http-error-control");
        // Keep the valid JWKS body: only the HTTP status makes the fetch fail.
        assertEndpointRecovery(principalUrl, "http-error",
                new EndpointResponse(SC_SERVICE_UNAVAILABLE, ENDPOINT.jwks()));
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testMalformedJsonAndRecovery(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "malformed-control");
        assertEndpointRecovery(principalUrl, "malformed",
                new EndpointResponse(SC_OK, "{\"keys\":[".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testCacheReuse(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        String path = "cache-reuse";
        assertRemotePrincipal(principalUrl, path);
        assertEquals("Initial authentication must fetch once", 1, ENDPOINT.requests.get(path).get());
        ENDPOINT.responses.put(path, new EndpointResponse(SC_SERVICE_UNAVAILABLE, ENDPOINT.jwks()));
        try {
            // Both published keys must remain usable without contacting the now failing endpoint.
            for (int i = 0; i < 3; i++) {
                assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                        ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys), SC_OK));
                assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                        ENDPOINT.token(path, SECOND_KEY_ID, ENDPOINT.secondKeys), SC_OK));
            }
            assertEquals("Cached keys must avoid further HTTP requests", 1, ENDPOINT.requests.get(path).get());
        } finally {
            ENDPOINT.responses.remove(path);
        }
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testUnknownKeyFetchBound(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl);
        String path = "unknown-bound";
        assertRemotePrincipal(principalUrl, path);
        // A burst of distinct unknown IDs must not trigger a fetch for every rejected token.
        for (int i = 0; i < 3; i++) {
            makeCallWithTokenAuthn(principalUrl,
                    ENDPOINT.token(path, "unknown-signer-" + i, ENDPOINT.firstKeys), SC_UNAUTHORIZED);
        }
        assertEquals("Unknown IDs must respect the minimum fetch interval", 1, ENDPOINT.requests.get(path).get());
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys), SC_OK));
        assertEquals("Unknown IDs must retain the cached valid key", 1, ENDPOINT.requests.get(path).get());
    }

    private static void assertEndpointRecovery(URL principalUrl, String path, EndpointResponse failure) throws Exception {
        assertEquals("Failure must use an unfetched endpoint", 0, ENDPOINT.requests.get(path).get());
        String token = ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys);
        ENDPOINT.responses.put(path, failure);
        try {
            makeCallWithTokenAuthn(principalUrl, token, SC_UNAUTHORIZED);
            assertEquals("The failing endpoint must receive one request", 1, ENDPOINT.requests.get(path).get());
            ENDPOINT.responses.remove(path);
            // Retry the identical token and URL against the healthy response without recreating the realm.
            assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));
            assertEquals("Recovery must fetch the healthy response", 2, ENDPOINT.requests.get(path).get());
            assertEquals("JWKS must be fetched using GET", 0, ENDPOINT.nonGetRequests.get());
        } finally {
            ENDPOINT.responses.remove(path);
        }
    }

    private static void assertTlsRejected(URL principalUrl, String path) throws Exception {
        String listener = JwksEndpoint.listener(path);
        int attempts = ENDPOINT.tlsAttempts.get(listener).get();
        makeCallWithTokenAuthn(principalUrl, ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys), SC_UNAUTHORIZED);
        assertTrue("TLS rejection must follow an actual connection attempt", ENDPOINT.tlsAttempts.get(listener).get() > attempts);
        assertEquals("TLS rejection must prevent the HTTP request", 0, ENDPOINT.requests.get(path).get());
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
            String allowed = String.join(" ", ALLOWED_ENDPOINTS.stream().map(ENDPOINT::url).toList());
            return new SystemProperty[] {
                    new DefaultSystemProperty("wildfly.elytron.jwt.allowed.jku.values." + NAME, allowed),
                    new DefaultSystemProperty("wildfly.elytron.jwt.allowed.jku.values." + COMBINED_REALM, allowed),
                    new DefaultSystemProperty("wildfly.elytron.jwt.allowed.jku.values." + ANY_HOSTNAME_REALM, allowed)
            };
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
                    .withJwt(TokenRealm.jwtBuilder().withClientSslContext(NAME).withHostNameVerificationPolicy("DEFAULT")
                            .withIssuer(SignedJwtTokenRealmTestCase.ISSUER)
                            .withAudience(SignedJwtTokenRealmTestCase.AUDIENCE).build())
                    .build());
            SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, NAME);
            elements.add(TokenRealm.builder(ANY_HOSTNAME_REALM)
                    .withJwt(TokenRealm.jwtBuilder().withClientSslContext(NAME).withHostNameVerificationPolicy("ANY")
                            .withIssuer(SignedJwtTokenRealmTestCase.ISSUER)
                            .withAudience(SignedJwtTokenRealmTestCase.AUDIENCE).build())
                    .build());
            SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, ANY_HOSTNAME_REALM);
            for (String realm : List.of(COMBINED_REALM, NO_ALLOWLIST_REALM)) {
                elements.add(TokenRealm.builder(realm)
                        .withJwt(TokenRealm.jwtBuilder().withClientSslContext(NAME)
                                .withPublicKey(SignedJwtTokenRealmTestCase.publicKeyPem(ENDPOINT.defaultKeys.getPublic()))
                                .withKeyMap(Map.of(
                                        FIRST_KEY_ID, SignedJwtTokenRealmTestCase.publicKeyPem(ENDPOINT.localKeys.getPublic()),
                                        LOCAL_ONLY_KEY_ID, SignedJwtTokenRealmTestCase.publicKeyPem(ENDPOINT.localKeys.getPublic())))
                                .withIssuer(SignedJwtTokenRealmTestCase.ISSUER)
                                .withAudience(SignedJwtTokenRealmTestCase.AUDIENCE).build())
                        .build());
                SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, realm);
            }
            return elements.toArray(new ConfigurableElement[0]);
        }
    }

    private record EndpointResponse(int status, byte[] body) {
    }

    private static final class JwksEndpoint {
        private final Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();
        private final Map<String, EndpointResponse> responses = new ConcurrentHashMap<>();
        private final AtomicInteger nonGetRequests = new AtomicInteger();
        private final Map<String, AtomicInteger> tlsAttempts = new ConcurrentHashMap<>();
        private final Map<String, HttpsServer> servers = new LinkedHashMap<>();
        private final Map<String, Integer> ports = new LinkedHashMap<>();
        private Path directory;
        private String host;
        private ExecutorService executor;
        private KeyPair firstKeys;
        private KeyPair secondKeys;
        private KeyPair defaultKeys;
        private KeyPair localKeys;
        private long expiresAt;

        private void start(String host) throws Exception {
            this.host = host;
            requests.clear();
            responses.clear();
            ports.clear();
            tlsAttempts.clear();
            nonGetRequests.set(0);
            directory = Files.createTempDirectory(Path.of("target"), NAME + "-").toAbsolutePath();
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            firstKeys = generator.generateKeyPair();
            secondKeys = generator.generateKeyPair();
            defaultKeys = generator.generateKeyPair();
            localKeys = generator.generateKeyPair();
            expiresAt = Instant.now().getEpochSecond() + 3600;
            SelfSignedX509CertificateAndSigningKey trusted = identity(new GeneralName.IPAddress(host));
            SelfSignedX509CertificateAndSigningKey untrusted = identity(new GeneralName.IPAddress(host));
            SelfSignedX509CertificateAndSigningKey mismatch = identity(new GeneralName.DNSName("unrelated.wildfly.test"));
            KeyStore trust = KeyStore.getInstance("PKCS12");
            trust.load(null, null);
            trust.setCertificateEntry("jwks-server", trusted.getSelfSignedCertificate());
            trust.setCertificateEntry("jwks-mismatched-host", mismatch.getSelfSignedCertificate());
            try (var out = Files.newOutputStream(directory.resolve("trust.p12"))) {
                trust.store(out, PASSWORD.toCharArray());
            }
            executor = Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, NAME + "-https");
                thread.setDaemon(true);
                return thread;
            });
            startListener("trusted", trusted);
            startListener("untrusted", untrusted);
            startListener("hostname", mismatch);
            startListener("unavailable", trusted);
        }

        private static SelfSignedX509CertificateAndSigningKey identity(GeneralName alternativeName) {
            ZonedDateTime now = ZonedDateTime.now();
            return SelfSignedX509CertificateAndSigningKey.builder()
                    .setDn(new X500Principal("CN=JWKS test endpoint"))
                    .setKeyAlgorithmName("RSA").setKeySize(2048).setSignatureAlgorithmName("SHA256withRSA")
                    .setNotValidBefore(now.minusDays(1)).setNotValidAfter(now.plusDays(30))
                    .addExtension(new SubjectAlternativeNamesExtension(false, List.of(alternativeName)))
                    .build();
        }

        private void startListener(String name, SelfSignedX509CertificateAndSigningKey identity) throws Exception {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(null, null);
            keys.setKeyEntry("jwks-server", identity.getSigningKey(), PASSWORD.toCharArray(),
                    new X509Certificate[] { identity.getSelfSignedCertificate() });
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keys, PASSWORD.toCharArray());
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(keyManagers.getKeyManagers(), null, null);
            HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName(host), 0), 0);
            servers.put(name, server);
            ports.put(name, server.getAddress().getPort());
            AtomicInteger attempts = new AtomicInteger();
            tlsAttempts.put(name, attempts);
            server.setHttpsConfigurator(new HttpsConfigurator(ssl) {
                @Override
                public void configure(HttpsParameters parameters) {
                    attempts.incrementAndGet();
                    super.configure(parameters);
                }
            });
            server.setExecutor(executor);
            byte[] response = jwks();
            List<String> paths = new ArrayList<>(ALLOWED_ENDPOINTS);
            paths.addAll(REJECTED_ENDPOINTS);
            for (String path : paths) {
                if (!name.equals(listener(path))) {
                    continue;
                }
                byte[] pathResponse = "no-allowlist".equals(path)
                        ? ("{\"keys\":[" + jwk(FIRST_KEY_ID, localKeys) + "]}").getBytes(StandardCharsets.UTF_8)
                        : response;
                AtomicInteger count = new AtomicInteger();
                requests.put(path, count);
                server.createContext("/" + path, exchange -> {
                    try (exchange) {
                        count.incrementAndGet();
                        if (!"GET".equals(exchange.getRequestMethod())) {
                            nonGetRequests.incrementAndGet();
                        }
                        EndpointResponse selected = responses.getOrDefault(path, new EndpointResponse(SC_OK, pathResponse));
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(selected.status(), selected.body().length);
                        exchange.getResponseBody().write(selected.body());
                    }
                });
            }
            server.start();
        }

        private byte[] jwks() {
            return ("{\"keys\":[" + jwk(FIRST_KEY_ID, firstKeys) + "," + jwk(SECOND_KEY_ID, secondKeys) + "]}")
                    .getBytes(StandardCharsets.UTF_8);
        }

        private String url(String path) {
            return "https://" + NetworkUtils.formatPossibleIpv6Address(host) + ":"
                    + ports.get(listener(path)) + "/" + path;
        }

        private static String listener(String path) {
            if (path.startsWith("unavailable")) {
                return "unavailable";
            }
            if (path.startsWith("untrusted-")) {
                return "untrusted";
            }
            if (path.startsWith("hostname-")) {
                return "hostname";
            }
            return "trusted";
        }

        private String token(String path, String keyId, KeyPair signer) throws Exception {
            String header = "{\"alg\":\"RS256\",\"typ\":\"JWT\""
                    + (keyId == null ? "" : ",\"kid\":\"" + keyId + "\"")
                    + (path == null ? "" : ",\"jku\":\"" + url(path) + "\"") + "}";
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
                for (HttpsServer server : servers.values()) {
                    server.stop(0);
                }
                servers.clear();
                ports.clear();
                responses.clear();
                if (executor != null) {
                    executor.shutdownNow();
                    executor = null;
                }
            } finally {
                firstKeys = null;
                secondKeys = null;
                defaultKeys = null;
                localKeys = null;
                if (directory != null) {
                    Files.deleteIfExists(directory.resolve("trust.p12"));
                    Files.deleteIfExists(directory);
                    directory = null;
                }
            }
        }
    }
}
