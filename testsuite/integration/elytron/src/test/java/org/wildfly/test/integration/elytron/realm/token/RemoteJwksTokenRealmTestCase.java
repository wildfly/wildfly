/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.apache.http.HttpStatus.SC_OK;
import static org.apache.http.HttpStatus.SC_SERVICE_UNAVAILABLE;
import static org.apache.http.HttpStatus.SC_UNAUTHORIZED;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.wildfly.test.integration.elytron.realm.token.JwksTestSupport.FIRST_KEY_ID;
import static org.wildfly.test.integration.elytron.realm.token.JwksTestSupport.LOCAL_ONLY_KEY_ID;
import static org.wildfly.test.integration.elytron.realm.token.JwksTestSupport.PRINCIPAL;
import static org.wildfly.test.integration.elytron.realm.token.JwksTestSupport.SECOND_KEY_ID;

import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.http.HttpHeaders;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.util.EntityUtils;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.OperateOnDeployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.arquillian.setup.SnapshotServerSetupTask;
import org.jboss.as.test.integration.security.common.AbstractSystemPropertiesServerSetupTask;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.CredentialReference;
import org.wildfly.test.security.common.elytron.SimpleClientSslContext;
import org.wildfly.test.security.common.elytron.SimpleKeyStore;
import org.wildfly.test.security.common.elytron.SimpleTrustManager;
import org.wildfly.test.security.common.elytron.TokenRealm;

/**
 * Remote JWT verification keys fetched over HTTPS by the installed token-realm validator.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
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
    private static final String PASSWORD = "test-password";
    private static final List<String> ALLOWED_ENDPOINTS = List.of("keys", "unknown", "mismatch", "selection",
            "fallback", "allowlist-control", "no-allowlist", "tls-control-untrusted", "tls-control-hostname",
            "tls-control-any", "tls-control-any-untrusted", "untrusted-default", "untrusted-any",
            "hostname-default", "hostname-any", "unavailable-control", "unavailable",
            "http-error-control", "http-error", "malformed-control", "malformed",
            "cache-reuse", "unknown-bound");
    private static final JwksTestSupport ENDPOINT = new JwksTestSupport();

    /** Remote-only JWT verification with trusted TLS and DEFAULT hostname verification. */
    @Deployment(name = NAME)
    public static WebArchive deployment() {
        return TokenRealmTestSupport.deployment(NAME);
    }

    /** Default, local-map and remote keys together to verify selection and no fallback. */
    @Deployment(name = COMBINED_REALM)
    public static WebArchive combinedDeployment() {
        return TokenRealmTestSupport.deployment(COMBINED_REALM);
    }

    /** Local-key success and forbidden remote contact when no JKU allowlist exists. */
    @Deployment(name = NO_ALLOWLIST_REALM)
    public static WebArchive noAllowlistDeployment() {
        return TokenRealmTestSupport.deployment(NO_ALLOWLIST_REALM);
    }

    /** Remote verification under ANY, retaining certificate-trust enforcement. */
    @Deployment(name = ANY_HOSTNAME_REALM)
    public static WebArchive anyHostnameDeployment() {
        return TokenRealmTestSupport.deployment(ANY_HOSTNAME_REALM);
    }

    /** Authenticates tokens signed by either key published by the trusted HTTPS JWKS endpoint. */
    @Test
    @OperateOnDeployment(NAME)
    public void testRemoteKeys(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("keys");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "keys");
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("keys", SECOND_KEY_ID, ENDPOINT.secondKeys()), SC_OK));
    }

    /** Rejects an unknown kid after fetching the remote key set and verifying a known signer. */
    @Test
    @OperateOnDeployment(NAME)
    public void testUnknownRemoteKeyId(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("unknown");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "unknown");
        // Change only kid: the signature still uses the first published key.
        makeCallWithTokenAuthn(principalUrl, ENDPOINT.token("unknown", "unknown-signer", ENDPOINT.firstKeys()), SC_UNAUTHORIZED);
    }

    /** Rejects a signature from another published key when kid selects a different remote key. */
    @Test
    @OperateOnDeployment(NAME)
    public void testRemoteKeyMismatch(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("mismatch");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "mismatch");
        // Both keys are published, but the second key cannot sign for the first key's ID.
        makeCallWithTokenAuthn(principalUrl, ENDPOINT.token("mismatch", FIRST_KEY_ID, ENDPOINT.secondKeys()), SC_UNAUTHORIZED);
    }

    /** Selects default, local-map and remote keys from kid and jku without unnecessary remote contact. */
    @Test
    @OperateOnDeployment(COMBINED_REALM)
    public void testKeySourceSelection(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("selection");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, null, ENDPOINT.defaultKeys()), SC_OK));
        // Without kid, even a jku header must leave the default key selected.
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("selection", null, ENDPOINT.defaultKeys()), SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, FIRST_KEY_ID, ENDPOINT.localKeys()), SC_OK));
        assertEquals("Default and map selection must not fetch remote keys", 0, ENDPOINT.requestCount("selection"));
        // The same kid exists in the map with a different key: jku must select the remote key.
        assertRemotePrincipal(principalUrl, "selection");
    }

    /** Rejects failure of the selected key source instead of falling back to another configured key. */
    @Test
    @OperateOnDeployment(COMBINED_REALM)
    public void testNoFallbackAfterSelectionFailure(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("fallback");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, null, ENDPOINT.defaultKeys()), SC_OK));
        // Adding an unknown kid must not fall back to the otherwise valid default key.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, "unknown-signer", ENDPOINT.defaultKeys()), SC_UNAUTHORIZED);
        // A known kid must also prevent use of the default key when its signature does not match.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, FIRST_KEY_ID, ENDPOINT.defaultKeys()), SC_UNAUTHORIZED);

        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, LOCAL_ONLY_KEY_ID, ENDPOINT.localKeys()), SC_OK));
        assertEquals("Local selection must not fetch remote keys", 0, ENDPOINT.requestCount("fallback"));
        // Adding jku selects a set without this ID; the matching local key must not be used.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("fallback", LOCAL_ONLY_KEY_ID, ENDPOINT.localKeys()), SC_UNAUTHORIZED);
        assertTrue("The allowed remote source must be consulted", ENDPOINT.requestCount("fallback") > 0);

        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("fallback", FIRST_KEY_ID, ENDPOINT.firstKeys()), SC_OK));
        // The selected remote key exists, but neither the local map key nor the default key may replace it.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("fallback", FIRST_KEY_ID, ENDPOINT.localKeys()), SC_UNAUTHORIZED);
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("fallback", FIRST_KEY_ID, ENDPOINT.defaultKeys()), SC_UNAUTHORIZED);
        assertEquals("JWKS must be fetched using GET", 0, ENDPOINT.nonGetRequestCount());
    }

    /** Rejects an unlisted jku without contacting it, after an allowed-URL authentication control. */
    @Test
    @OperateOnDeployment(NAME)
    public void testUnlistedJku(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("allowlist-control");
        ENDPOINT.serveKeys("unlisted");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "allowlist-control");
        // Only jku changes; the unlisted endpoint serves the same valid key set.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("unlisted", FIRST_KEY_ID, ENDPOINT.firstKeys()), SC_UNAUTHORIZED);
        assertEquals("An unlisted URL must never be contacted", 0, ENDPOINT.requestCount("unlisted"));
    }

    /** Rejects remote key contact when no allowlist exists, retaining a successful local-key control. */
    @Test
    @OperateOnDeployment(NO_ALLOWLIST_REALM)
    public void testAbsentJkuAllowlist(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("no-allowlist");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(null, FIRST_KEY_ID, ENDPOINT.localKeys()), SC_OK));
        // Only jku changes. This endpoint publishes the same key as the local map.
        makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token("no-allowlist", FIRST_KEY_ID, ENDPOINT.localKeys()), SC_UNAUTHORIZED);
        assertEquals("An absent allowlist must prevent endpoint contact", 0, ENDPOINT.requestCount("no-allowlist"));
    }

    /** Rejects an untrusted server certificate before sending HTTP, after a trusted TLS control. */
    @Test
    @OperateOnDeployment(NAME)
    public void testUntrustedCertificate(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("tls-control-untrusted");
        ENDPOINT.serveKeys("untrusted-default");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "tls-control-untrusted");
        assertTlsRejected(principalUrl, "untrusted-default");
    }

    /** Rejects a trusted certificate with the wrong hostname under DEFAULT without sending HTTP. */
    @Test
    @OperateOnDeployment(NAME)
    public void testHostnameMismatch(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("tls-control-hostname");
        ENDPOINT.serveKeys("hostname-default");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "tls-control-hostname");
        assertTlsRejected(principalUrl, "hostname-default");
    }

    /** Accepts a trusted mismatched-host certificate when hostname verification is explicitly ANY. */
    @Test
    @OperateOnDeployment(ANY_HOSTNAME_REALM)
    public void testAnyHostnamePolicy(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("tls-control-any");
        ENDPOINT.serveKeys("hostname-any");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "tls-control-any");
        // The certificate is trusted but has only an unrelated DNS SAN, rather than the endpoint's IP SAN.
        assertRemotePrincipal(principalUrl, "hostname-any");
    }

    /** Retains certificate-trust rejection when hostname verification is ANY. */
    @Test
    @OperateOnDeployment(ANY_HOSTNAME_REALM)
    public void testAnyHostnamePolicyRetainsTrust(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("tls-control-any-untrusted");
        ENDPOINT.serveKeys("untrusted-any");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "tls-control-any-untrusted");
        assertTlsRejected(principalUrl, "untrusted-any");
    }

    /** Rejects requests to a stopped previously working listener without accepting cached or implicit results. */
    @Test
    @OperateOnDeployment(NAME)
    public void testUnavailableEndpoint(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("unavailable-control");
        ENDPOINT.serveKeys("unavailable");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "unavailable-control");
        String token = ENDPOINT.token("unavailable", FIRST_KEY_ID, ENDPOINT.firstKeys());
        // Stop a known working listener; the new path has no cached keys to mask its unavailability.
        ENDPOINT.stopListener("unavailable");
        makeCallWithTokenAuthn(principalUrl, token, SC_UNAUTHORIZED);
        assertEquals("The stopped listener must receive no HTTP request", 0, ENDPOINT.requestCount("unavailable"));
    }

    /** Rejects HTTP 503 with a valid response body, then eventually authenticates the same token at the repaired URL. */
    @Test
    @OperateOnDeployment(NAME)
    public void testHttpErrorAndRecovery(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("http-error-control");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "http-error-control");
        // Keep the valid JWKS body: only the HTTP status makes the fetch fail.
        assertEndpointRecovery(principalUrl, "http-error",
                new EndpointResponse(SC_SERVICE_UNAVAILABLE, ENDPOINT.jwks()));
    }

    /** Rejects malformed JSON, then eventually authenticates the same token at the same repaired URL. */
    @Test
    @OperateOnDeployment(NAME)
    public void testMalformedJsonAndRecovery(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("malformed-control");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        assertRemotePrincipal(principalUrl, "malformed-control");
        assertEndpointRecovery(principalUrl, "malformed",
                new EndpointResponse(SC_OK, "{\"keys\":["));
    }

    /** Reuses both cached remote keys without fetching again while the endpoint returns HTTP 503. */
    @Test
    @OperateOnDeployment(NAME)
    public void testCacheReuse(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("cache-reuse");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        String path = "cache-reuse";
        assertRemotePrincipal(principalUrl, path);
        assertEquals("Initial authentication must fetch once", 1, ENDPOINT.requestCount(path));
        ENDPOINT.respond(path, SC_SERVICE_UNAVAILABLE, ENDPOINT.jwks());
        try {
            // Both published keys must remain usable without contacting the now failing endpoint.
            for (int i = 0; i < 3; i++) {
                assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                        ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys()), SC_OK));
                assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                        ENDPOINT.token(path, SECOND_KEY_ID, ENDPOINT.secondKeys()), SC_OK));
            }
            assertEquals("Cached keys must avoid further HTTP requests", 1, ENDPOINT.requestCount(path));
        } finally {
            ENDPOINT.serveKeys(path);
        }
    }

    /** Bounds immediate fetching for distinct unknown key IDs and retains the cached valid key. */
    @Test
    @OperateOnDeployment(NAME)
    public void testUnknownKeyFetchBound(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.serveKeys("unknown-bound");
        URL principalUrl = TokenRealmTestSupport.principalUrl(deploymentUrl);
        String path = "unknown-bound";
        assertRemotePrincipal(principalUrl, path);
        // A burst of distinct unknown IDs must not trigger a fetch for every rejected token.
        for (int i = 0; i < 3; i++) {
            makeCallWithTokenAuthn(principalUrl,
                    ENDPOINT.token(path, "unknown-signer-" + i, ENDPOINT.firstKeys()), SC_UNAUTHORIZED);
        }
        assertEquals("Unknown IDs must respect the minimum fetch interval", 1, ENDPOINT.requestCount(path));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys()), SC_OK));
        assertEquals("Unknown IDs must retain the cached valid key", 1, ENDPOINT.requestCount(path));
    }

    private static void assertEndpointRecovery(URL principalUrl, String path, EndpointResponse failure) throws Exception {
        assertEquals("Failure must use an unfetched endpoint", 0, ENDPOINT.requestCount(path));
        String token = ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys());
        ENDPOINT.respond(path, failure.status(), failure.body());
        try {
            makeCallWithTokenAuthn(principalUrl, token, SC_UNAUTHORIZED);
            assertEquals("The failing endpoint must receive one request", 1, ENDPOINT.requestCount(path));
            ENDPOINT.serveKeys(path);
            // Failed fetches may be throttled; retry the same token and URL without recreating the realm.
            assertEventuallyAuthenticated(principalUrl, token);
            assertEquals("Recovery must fetch the healthy response", 2, ENDPOINT.requestCount(path));
            assertEquals("JWKS must be fetched using GET", 0, ENDPOINT.nonGetRequestCount());
        } finally {
            ENDPOINT.serveKeys(path);
        }
    }

    private static void assertEventuallyAuthenticated(URL principalUrl, String token) throws Exception {
        long started = System.nanoTime();
        RequestConfig timeouts = RequestConfig.custom().setConnectTimeout(5_000).setSocketTimeout(5_000).build();
        try (CloseableHttpClient client = HttpClientBuilder.create().setDefaultRequestConfig(timeouts).build()) {
            HttpGet request = new HttpGet(principalUrl.toURI());
            request.setHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
            while (true) {
                try (CloseableHttpResponse response = client.execute(request)) {
                    int status = response.getStatusLine().getStatusCode();
                    if (status == SC_OK) {
                        assertEquals(PRINCIPAL, EntityUtils.toString(response.getEntity()));
                        return;
                    }
                    assertEquals("Only unauthorised responses are expected while JWKS fetching is throttled",
                            SC_UNAUTHORIZED, status);
                }
                assertTrue("The repaired JWKS endpoint did not allow authentication within 30 seconds",
                        System.nanoTime() - started < TimeUnit.SECONDS.toNanos(30));
                Thread.sleep(100);
            }
        }
    }

    private static void assertTlsRejected(URL principalUrl, String path) throws Exception {
        int attempts = ENDPOINT.tlsAttemptCount(path);
        makeCallWithTokenAuthn(principalUrl, ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys()), SC_UNAUTHORIZED);
        assertTrue("TLS rejection must follow an actual connection attempt", ENDPOINT.tlsAttemptCount(path) > attempts);
        assertEquals("TLS rejection must prevent the HTTP request", 0, ENDPOINT.requestCount(path));
    }

    private static void assertRemotePrincipal(URL principalUrl, String path) throws Exception {
        assertEquals("Each case must start with an unfetched endpoint", 0, ENDPOINT.requestCount(path));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                ENDPOINT.token(path, FIRST_KEY_ID, ENDPOINT.firstKeys()), SC_OK));
        assertTrue("The configured HTTPS JWKS endpoint was never contacted", ENDPOINT.requestCount(path) > 0);
        assertEquals("JWKS must be fetched using GET", 0, ENDPOINT.nonGetRequestCount());
    }

    @After
    public void verifyEndpoints() {
        try {
            ENDPOINT.assertConfigured();
        } finally {
            ENDPOINT.reset();
        }
    }

    /** Starts trusted, untrusted, mismatched-host and stoppable HTTPS listeners with independent signing keys. */
    static class EndpointSetupTask extends TokenEndpointSetupTask {
        @Override
        protected void startEndpoints(String host) throws Exception {
            ENDPOINT.start(this, host, NAME, PASSWORD);
        }
    }

    /** Allowlists only the intended fresh JWKS paths per realm; the no-allowlist realm deliberately has no property. */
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

    /**
     * Contrasts remote-only and combined key sources, DEFAULT and ANY hostname policies, and absence of a JKU
     * allowlist.
     */
    static class ElytronSetupTask extends AbstractElytronSetupTask {
        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();
            elements.add(SimpleKeyStore.builder().withName(NAME)
                    .withPath(org.wildfly.test.security.common.elytron.Path.builder()
                            .withPath(ENDPOINT.trustStore().toString()).build())
                    .withCredentialReference(CredentialReference.builder().withClearText(PASSWORD).build())
                    .withType("PKCS12").withRequired(true).build());
            elements.add(SimpleTrustManager.builder().withName(NAME).withKeyStore(NAME).build());
            elements.add(SimpleClientSslContext.builder().withName(NAME).withTrustManager(NAME).build());
            elements.add(TokenRealm.builder(NAME)
                    .withJwt(TokenRealm.jwtBuilder().withClientSslContext(NAME).withHostNameVerificationPolicy("DEFAULT")
                            .withIssuer(JwtTestSupport.ISSUER)
                            .withAudience(JwtTestSupport.AUDIENCE).build())
                    .build());
            TokenRealmTestSupport.addHttpAuthentication(elements, NAME);
            elements.add(TokenRealm.builder(ANY_HOSTNAME_REALM)
                    .withJwt(TokenRealm.jwtBuilder().withClientSslContext(NAME).withHostNameVerificationPolicy("ANY")
                            .withIssuer(JwtTestSupport.ISSUER)
                            .withAudience(JwtTestSupport.AUDIENCE).build())
                    .build());
            TokenRealmTestSupport.addHttpAuthentication(elements, ANY_HOSTNAME_REALM);
            for (String realm : List.of(COMBINED_REALM, NO_ALLOWLIST_REALM)) {
                elements.add(TokenRealm.builder(realm)
                        .withJwt(TokenRealm.jwtBuilder().withClientSslContext(NAME)
                                .withPublicKey(JwtTestSupport.publicKeyPem(ENDPOINT.defaultKeys().getPublic()))
                                .withKeyMap(Map.of(
                                        FIRST_KEY_ID, JwtTestSupport.publicKeyPem(ENDPOINT.localKeys().getPublic()),
                                        LOCAL_ONLY_KEY_ID, JwtTestSupport.publicKeyPem(ENDPOINT.localKeys().getPublic())))
                                .withIssuer(JwtTestSupport.ISSUER)
                                .withAudience(JwtTestSupport.AUDIENCE).build())
                        .build());
                TokenRealmTestSupport.addHttpAuthentication(elements, realm);
            }
            return elements.toArray(new ConfigurableElement[0]);
        }
    }

    private record EndpointResponse(int status, String body) {
    }
}
