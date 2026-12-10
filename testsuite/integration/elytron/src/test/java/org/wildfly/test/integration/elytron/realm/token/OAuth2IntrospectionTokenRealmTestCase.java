/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static jakarta.servlet.http.HttpServletResponse.SC_FORBIDDEN;
import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static jakarta.servlet.http.HttpServletResponse.SC_SERVICE_UNAVAILABLE;
import static jakarta.servlet.http.HttpServletResponse.SC_UNAUTHORIZED;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;

import java.io.StringReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;

import com.sun.net.httpserver.HttpServer;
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
import org.jboss.as.test.integration.security.common.CoreUtils;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.TokenRealm;

/**
 * OAuth2 introspection through a management-configured token realm and a secured application.
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        SnapshotServerSetupTask.class,
        OAuth2IntrospectionTokenRealmTestCase.EndpointSetupTask.class,
        OAuth2IntrospectionTokenRealmTestCase.ElytronSetupTask.class
})
public class OAuth2IntrospectionTokenRealmTestCase {

    static final String NAME = "oauth2-introspection-token-realm";
    static final String CLIENT_ID = "introspection-client";
    static final String CLIENT_SECRET = "introspection-test-secret";
    static final String PRINCIPAL = "introspected-user@wildfly.org";
    static final String TOKEN = "opaque-access-token";
    private static final String UNAVAILABLE_REALM = NAME + "-unavailable";
    private static final String CUSTOM_PRINCIPAL_REALM = NAME + "-custom-principal";
    private static final String AUTHORIZATION_DEPLOYMENT = NAME + "-authorization";
    private static final String CLAIMS = "\"username\":\"" + PRINCIPAL + "\",\"groups\":[\"userA\"]";
    private static final String ACTIVE_RESPONSE = "{\"active\":true," + CLAIMS + "}";
    private static final Endpoint ENDPOINT = new Endpoint();
    private static final Endpoint UNAVAILABLE_ENDPOINT = new Endpoint();

    @Deployment(name = NAME)
    public static WebArchive deployment() {
        return SignedJwtTokenRealmTestCase.deployment(NAME);
    }

    @Deployment(name = UNAVAILABLE_REALM)
    public static WebArchive unavailableDeployment() {
        return SignedJwtTokenRealmTestCase.deployment(UNAVAILABLE_REALM);
    }

    @Deployment(name = CUSTOM_PRINCIPAL_REALM)
    public static WebArchive customPrincipalDeployment() {
        return SignedJwtTokenRealmTestCase.deployment(CUSTOM_PRINCIPAL_REALM);
    }

    @Deployment(name = AUTHORIZATION_DEPLOYMENT)
    public static WebArchive authorizationDeployment() {
        return SignedJwtTokenRealmTestCase.authorizationDeployment(AUTHORIZATION_DEPLOYMENT, NAME);
    }

    @Test
    @OperateOnDeployment(CUSTOM_PRINCIPAL_REALM)
    public void testCustomPrincipal(@ArquillianResource URL deploymentUrl) throws Exception {
        // Distinct claims prove that the configured sub claim supplies the application principal.
        ENDPOINT.response = "{\"active\":true," + CLAIMS + ",\"sub\":\"custom-introspected-user\"}";
        assertEquals("custom-introspected-user", makeCallWithTokenAuthn(
                SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), TOKEN, SC_OK));
        assertRequest(TOKEN, 1);
    }

    @Test
    @OperateOnDeployment(AUTHORIZATION_DEPLOYMENT)
    public void testIdentityAttributes(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.response = authorizationResponse("[\"userA\",\"auditor\"]");
        Properties identity = identity(deploymentUrl);
        assertEquals(PRINCIPAL, identity.getProperty("principal"));
        assertEquals("engineering", identity.getProperty("department"));
        assertEquals("alpha,beta", identity.getProperty("projects"));
        assertEquals("userA,auditor", identity.getProperty("groups"));
        assertRequest(TOKEN, 1);
    }

    @Test
    @OperateOnDeployment(AUTHORIZATION_DEPLOYMENT)
    public void testRolesAndAccess(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.response = authorizationResponse("[\"userA\",\"auditor\"]");
        assertRoles(identity(deploymentUrl), "true");
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(new URL(deploymentUrl, "user"), TOKEN, SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(new URL(deploymentUrl, "audit"), TOKEN, SC_OK));
        makeCallWithTokenAuthn(new URL(deploymentUrl, "admin"), TOKEN, SC_FORBIDDEN);
        assertRequest(TOKEN, 4);

        // The same opaque token and principal lose userA access when only returned groups change.
        ENDPOINT.response = authorizationResponse("[\"auditor\"]");
        assertRoles(identity(deploymentUrl), "false");
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(new URL(deploymentUrl, "audit"), TOKEN, SC_OK));
        makeCallWithTokenAuthn(new URL(deploymentUrl, "user"), TOKEN, SC_FORBIDDEN);
        assertRequest(TOKEN, 7);
    }

    private static void assertRoles(Properties identity, String userRole) {
        assertEquals(PRINCIPAL, identity.getProperty("principal"));
        assertEquals(userRole, identity.getProperty("userA"));
        assertEquals("true", identity.getProperty("auditor"));
        assertEquals("false", identity.getProperty("admin"));
    }

    private static Properties identity(URL deploymentUrl) throws Exception {
        Properties identity = new Properties();
        identity.load(new StringReader(makeCallWithTokenAuthn(new URL(deploymentUrl, "identity"), TOKEN, SC_OK)));
        return identity;
    }

    private static String authorizationResponse(String groups) {
        return "{\"active\":true,\"username\":\"" + PRINCIPAL + "\",\"department\":\"engineering\","
                + "\"projects\":[\"alpha\",\"beta\"],\"groups\":" + groups + "}";
    }

    @Before
    public void prepareEndpoint() {
        ENDPOINT.reset();
    }

    @After
    public void resetEndpoint() {
        ENDPOINT.reset();
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testIntrospectionRequest(@ArquillianResource URL deploymentUrl) throws Exception {
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testOpaqueTokenFormEncoding(@ArquillianResource URL deploymentUrl) throws Exception {
        // These are legal Bearer token characters, but must be escaped in a form body.
        String token = "opaque+access/token==";
        assertActive(deploymentUrl, token);
        assertRequest(token, 1);
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testInactiveToken(@ArquillianResource URL deploymentUrl) throws Exception {
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);

        ENDPOINT.response = "{\"active\":false," + CLAIMS + "}";
        makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), TOKEN, SC_UNAUTHORIZED);
        assertRequest(TOKEN, 2);
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testMissingActive(@ArquillianResource URL deploymentUrl) throws Exception {
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);

        ENDPOINT.response = "{" + CLAIMS + "}";
        makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), TOKEN, SC_UNAUTHORIZED);
        assertRequest(TOKEN, 2);
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testIntrospectionClaimSemantics(@ArquillianResource URL deploymentUrl) throws Exception {
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);

        // Introspection trusts active; these returned claims are not independently JWT-validated.
        String[] additionalClaims = {
                "\"iss\":\"unlisted-introspection-issuer\"",
                "\"aud\":\"unlisted-introspection-audience\"",
                "\"exp\":1",
                "\"nbf\":" + (Instant.now().getEpochSecond() + 3600)
        };
        for (int i = 0; i < additionalClaims.length; i++) {
            ENDPOINT.response = "{\"active\":true," + CLAIMS + "," + additionalClaims[i] + "}";
            assertActive(deploymentUrl, TOKEN);
            assertRequest(TOKEN, i + 2);
        }

        // Change only active after the final successful response, keeping the same opaque token.
        ENDPOINT.response = ENDPOINT.response.replace("\"active\":true", "\"active\":false");
        makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), TOKEN, SC_UNAUTHORIZED);
        assertRequest(TOKEN, additionalClaims.length + 2);
    }

    @Test
    @OperateOnDeployment(UNAVAILABLE_REALM)
    public void testUnavailableEndpoint(@ArquillianResource URL deploymentUrl) throws Exception {
        assertActive(deploymentUrl, TOKEN);
        assertRequest(UNAVAILABLE_ENDPOINT, TOKEN, 1);

        // Stop a known working listener, retaining the realm's URL and the recorded control request.
        UNAVAILABLE_ENDPOINT.stopListener();
        makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), TOKEN, SC_INTERNAL_SERVER_ERROR);
        assertEquals("The stopped listener must receive no further requests", 1, UNAVAILABLE_ENDPOINT.requestCount());
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testHttpErrorAndRecovery(@ArquillianResource URL deploymentUrl) throws Exception {
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);

        // Keep the active response body valid; only the HTTP status changes.
        ENDPOINT.status = SC_SERVICE_UNAVAILABLE;
        makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), TOKEN, SC_UNAUTHORIZED);
        assertRequest(TOKEN, 2);

        ENDPOINT.status = SC_OK;
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 3);
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testMalformedJsonAndRecovery(@ArquillianResource URL deploymentUrl) throws Exception {
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);

        ENDPOINT.response = "{\"active\":true,";
        makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), TOKEN, SC_INTERNAL_SERVER_ERROR);
        assertRequest(TOKEN, 2);

        ENDPOINT.response = ACTIVE_RESPONSE;
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 3);
    }

    private static void assertActive(URL deploymentUrl, String token) throws Exception {
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(
                SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), token, SC_OK));
    }

    private static void assertRequest(String token, int count) {
        assertRequest(ENDPOINT, token, count);
    }

    static void assertRequest(Endpoint endpoint, String token, int count) {
        assertEquals("Each bearer authentication must contact the introspection endpoint once", count, endpoint.requests.size());
        RecordedRequest request = endpoint.requests.get(count - 1);
        assertEquals("POST", request.method);
        assertEquals("/introspect", request.uri);
        assertEquals("Basic " + Base64.getEncoder().encodeToString(
                (CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8)), request.authorization);
        assertEquals("application/x-www-form-urlencoded", request.contentType);

        Map<String, List<String>> parameters = new HashMap<>();
        for (String parameter : request.body.split("&")) {
            String[] pair = parameter.split("=", 2);
            assertEquals("Each form parameter must have a value", 2, pair.length);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            parameters.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
        }
        assertEquals(Map.of("token", List.of(token), "token_type_hint", List.of("access_token")), parameters);
    }

    static class EndpointSetupTask implements ServerSetupTask {
        @Override
        public void setup(ManagementClient managementClient, String containerId) throws Exception {
            try {
                String host = CoreUtils.stripSquareBrackets(managementClient.getMgmtAddress());
                ENDPOINT.start(host);
                UNAVAILABLE_ENDPOINT.start(host);
            } catch (Exception | Error e) {
                ENDPOINT.stop();
                UNAVAILABLE_ENDPOINT.stop();
                throw e;
            }
        }

        @Override
        public void tearDown(ManagementClient managementClient, String containerId) {
            ENDPOINT.stop();
            UNAVAILABLE_ENDPOINT.stop();
        }
    }

    static class ElytronSetupTask extends AbstractElytronSetupTask {
        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();
            elements.add(TokenRealm.builder(NAME)
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(CLIENT_ID).withClientSecret(CLIENT_SECRET)
                            .withIntrospectionUrl(ENDPOINT.url()).build())
                    .build());
            elements.add(TokenRealm.builder(CUSTOM_PRINCIPAL_REALM).withPrincipalClaim("sub")
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(CLIENT_ID).withClientSecret(CLIENT_SECRET)
                            .withIntrospectionUrl(ENDPOINT.url()).build()).build());
            elements.add(TokenRealm.builder(UNAVAILABLE_REALM)
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(CLIENT_ID).withClientSecret(CLIENT_SECRET)
                            .withIntrospectionUrl(UNAVAILABLE_ENDPOINT.url()).build()).build());
            SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, UNAVAILABLE_REALM);
            SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, CUSTOM_PRINCIPAL_REALM);
            SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, NAME);
            return elements.toArray(new ConfigurableElement[0]);
        }
    }

    private static final class RecordedRequest {
        private final String method;
        private final String uri;
        private final String authorization;
        private final String contentType;
        private final String body;

        private RecordedRequest(String method, String uri, String authorization, String contentType, String body) {
            this.method = method;
            this.uri = uri;
            this.authorization = authorization;
            this.contentType = contentType;
            this.body = body;
        }
    }

    static final class Endpoint {
        private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
        volatile String response = ACTIVE_RESPONSE;
        volatile int status = SC_OK;
        final AtomicInteger tlsAttempts = new AtomicInteger();
        private HttpServer server;
        private ExecutorService executor;
        private String host;
        private String scheme;

        void start(String host) throws Exception {
            start(host, null);
        }

        void start(String host, SSLContext sslContext) throws Exception {
            this.host = host;
            scheme = sslContext == null ? "http" : "https";
            executor = Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, NAME + "-endpoint");
                thread.setDaemon(true);
                return thread;
            });
            InetSocketAddress address = new InetSocketAddress(InetAddress.getByName(host), 0);
            if (sslContext == null) {
                server = HttpServer.create(address, 0);
            } else {
                HttpsServer https = HttpsServer.create(address, 0);
                server = https;
                https.setHttpsConfigurator(new HttpsConfigurator(sslContext) {
                    @Override
                    public void configure(HttpsParameters parameters) {
                        tlsAttempts.incrementAndGet();
                        super.configure(parameters);
                    }
                });
            }
            server.createContext("/introspect", exchange -> {
                try {
                    requests.add(new RecordedRequest(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                            exchange.getRequestHeaders().getFirst("Authorization"),
                            exchange.getRequestHeaders().getFirst("Content-Type"),
                            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                    byte[] body = response.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    // Do not let a connection authenticated under ANY mask a later DEFAULT check.
                    exchange.getResponseHeaders().set("Connection", "close");
                    exchange.sendResponseHeaders(status, body.length);
                    exchange.getResponseBody().write(body);
                } finally {
                    exchange.close();
                }
            });
            server.setExecutor(executor);
            server.start();
        }

        String url() {
            return scheme + "://" + NetworkUtils.formatPossibleIpv6Address(host) + ":" + server.getAddress().getPort() + "/introspect";
        }

        int requestCount() {
            return requests.size();
        }

        void reset() {
            response = ACTIVE_RESPONSE;
            status = SC_OK;
            requests.clear();
            tlsAttempts.set(0);
        }

        void stopListener() {
            if (server != null) {
                server.stop(0);
                server = null;
            }
        }

        void stop() {
            try {
                stopListener();
            } finally {
                server = null;
                if (executor != null) {
                    executor.shutdownNow();
                    executor = null;
                }
                reset();
                host = null;
                scheme = null;
            }
        }
    }
}
