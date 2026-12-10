/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.apache.http.HttpStatus.SC_FORBIDDEN;
import static org.apache.http.HttpStatus.SC_INTERNAL_SERVER_ERROR;
import static org.apache.http.HttpStatus.SC_OK;
import static org.apache.http.HttpStatus.SC_SERVICE_UNAVAILABLE;
import static org.apache.http.HttpStatus.SC_UNAUTHORIZED;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.ACTIVE_RESPONSE;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.CLAIMS;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.CLIENT_ID;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.CLIENT_SECRET;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.PRINCIPAL;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.TOKEN;

import java.io.StringReader;
import java.net.URL;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.OperateOnDeployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.arquillian.setup.SnapshotServerSetupTask;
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
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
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
    private static final String UNAVAILABLE_REALM = NAME + "-unavailable";
    private static final String CUSTOM_PRINCIPAL_REALM = NAME + "-custom-principal";
    private static final String AUTHORIZATION_DEPLOYMENT = NAME + "-authorization";
    private static final TokenEndpoint ENDPOINT = new TokenEndpoint();
    private static final TokenEndpoint UNAVAILABLE_ENDPOINT = new TokenEndpoint();

    /** Default username introspection, response failures and recovery. */
    @Deployment(name = NAME)
    public static WebArchive deployment() {
        return TokenRealmTestSupport.deployment(NAME);
    }

    /** A separate introspection listener that can be stopped after successful authentication. */
    @Deployment(name = UNAVAILABLE_REALM)
    public static WebArchive unavailableDeployment() {
        return TokenRealmTestSupport.deployment(UNAVAILABLE_REALM);
    }

    /** Introspection using the response's sub claim as the application principal. */
    @Deployment(name = CUSTOM_PRINCIPAL_REALM)
    public static WebArchive customPrincipalDeployment() {
        return TokenRealmTestSupport.deployment(CUSTOM_PRINCIPAL_REALM);
    }

    /** Introspected identity attributes and servlet role/access checks. */
    @Deployment(name = AUTHORIZATION_DEPLOYMENT)
    public static WebArchive authorizationDeployment() {
        return TokenRealmTestSupport.authorizationDeployment(AUTHORIZATION_DEPLOYMENT, NAME);
    }

    /** Uses the configured sub claim rather than the distinct username in an active introspection response. */
    @Test
    @OperateOnDeployment(CUSTOM_PRINCIPAL_REALM)
    public void testCustomPrincipal(@ArquillianResource URL deploymentUrl) throws Exception {
        // Distinct claims prove that the configured sub claim supplies the application principal.
        ENDPOINT.respond("/introspect", SC_OK, "{\"active\":true," + CLAIMS + ",\"sub\":\"custom-introspected-user\"}");
        assertEquals("custom-introspected-user", makeCallWithTokenAuthn(
                TokenRealmTestSupport.principalUrl(deploymentUrl), TOKEN, SC_OK));
        assertRequest(TOKEN, 1);
    }

    /** Exposes scalar and array token attributes, including all groups, to the authenticated application. */
    @Test
    @OperateOnDeployment(AUTHORIZATION_DEPLOYMENT)
    public void testIdentityAttributes(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, authorizationResponse("[\"userA\",\"auditor\"]"));
        Properties identity = identity(deploymentUrl);
        assertEquals(PRINCIPAL, identity.getProperty("principal"));
        assertEquals("engineering", identity.getProperty("department"));
        assertEquals("alpha,beta", identity.getProperty("projects"));
        assertEquals("userA,auditor", identity.getProperty("groups"));
        assertRequest(TOKEN, 1);
    }

    /** Maps token groups to servlet roles and revokes only the removed group's access while preserving the principal. */
    @Test
    @OperateOnDeployment(AUTHORIZATION_DEPLOYMENT)
    public void testRolesAndAccess(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, authorizationResponse("[\"userA\",\"auditor\"]"));
        assertRoles(identity(deploymentUrl), "true");
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(new URL(deploymentUrl, "user"), TOKEN, SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(new URL(deploymentUrl, "audit"), TOKEN, SC_OK));
        makeCallWithTokenAuthn(new URL(deploymentUrl, "admin"), TOKEN, SC_FORBIDDEN);
        assertRequest(TOKEN, 4);

        // The same opaque token and principal lose userA access when only returned groups change.
        ENDPOINT.respond("/introspect", SC_OK, authorizationResponse("[\"auditor\"]"));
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
        try {
            ENDPOINT.assertConfigured();
            UNAVAILABLE_ENDPOINT.assertConfigured();
        } finally {
            ENDPOINT.reset();
            UNAVAILABLE_ENDPOINT.reset();
        }
    }

    /** Authenticates an active opaque token and verifies the complete outgoing introspection request contract. */
    @Test
    @OperateOnDeployment(NAME)
    public void testIntrospectionRequest(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);
    }

    /** Preserves legal Bearer token characters through form encoding and decoding without adding parameters. */
    @Test
    @OperateOnDeployment(NAME)
    public void testOpaqueTokenFormEncoding(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
        // These are legal Bearer token characters, but must be escaped in a form body.
        String token = "opaque+access/token==";
        assertActive(deploymentUrl, token);
        assertRequest(token, 1);
    }

    /** Rejects the same opaque token when only the introspection response's active flag becomes false. */
    @Test
    @OperateOnDeployment(NAME)
    public void testInactiveToken(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);

        ENDPOINT.respond("/introspect", SC_OK, "{\"active\":false," + CLAIMS + "}");
        makeCallWithTokenAuthn(TokenRealmTestSupport.principalUrl(deploymentUrl), TOKEN, SC_UNAUTHORIZED);
        assertRequest(TOKEN, 2);
    }

    /** Rejects the same opaque token when only the introspection response's active flag is omitted. */
    @Test
    @OperateOnDeployment(NAME)
    public void testMissingActive(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);

        ENDPOINT.respond("/introspect", SC_OK, "{" + CLAIMS + "}");
        makeCallWithTokenAuthn(TokenRealmTestSupport.principalUrl(deploymentUrl), TOKEN, SC_UNAUTHORIZED);
        assertRequest(TOKEN, 2);
    }

    /** Trusts active introspection responses independently of returned JWT issuer, audience and time claims. */
    @Test
    @OperateOnDeployment(NAME)
    public void testIntrospectionClaimSemantics(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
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
            ENDPOINT.respond("/introspect", SC_OK, "{\"active\":true," + CLAIMS + "," + additionalClaims[i] + "}");
            assertActive(deploymentUrl, TOKEN);
            assertRequest(TOKEN, i + 2);
        }

        // Change only active after the final successful response, keeping the same opaque token.
        ENDPOINT.respond("/introspect", SC_OK, "{\"active\":false," + CLAIMS + ","
                + additionalClaims[additionalClaims.length - 1] + "}");
        makeCallWithTokenAuthn(TokenRealmTestSupport.principalUrl(deploymentUrl), TOKEN, SC_UNAUTHORIZED);
        assertRequest(TOKEN, additionalClaims.length + 2);
    }

    /** Rejects the same opaque token after its previously working introspection listener is stopped. */
    @Test
    @OperateOnDeployment(UNAVAILABLE_REALM)
    public void testUnavailableEndpoint(@ArquillianResource URL deploymentUrl) throws Exception {
        UNAVAILABLE_ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
        assertActive(deploymentUrl, TOKEN);
        IntrospectionTestSupport.assertRequest(UNAVAILABLE_ENDPOINT, TOKEN, 1);

        // Stop a known working listener, retaining the realm's URL and the recorded control request.
        UNAVAILABLE_ENDPOINT.stopListener();
        makeCallWithTokenAuthn(TokenRealmTestSupport.principalUrl(deploymentUrl), TOKEN, SC_INTERNAL_SERVER_ERROR);
        assertEquals("The stopped listener must receive no further requests", 1, UNAVAILABLE_ENDPOINT.requestCount());
    }

    /** Rejects HTTP 503 with a valid response body, then authenticates the same token at the repaired URL. */
    @Test
    @OperateOnDeployment(NAME)
    public void testHttpErrorAndRecovery(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);

        // Keep the active response body valid; only the HTTP status changes.
        ENDPOINT.respond("/introspect", SC_SERVICE_UNAVAILABLE, ACTIVE_RESPONSE);
        makeCallWithTokenAuthn(TokenRealmTestSupport.principalUrl(deploymentUrl), TOKEN, SC_UNAUTHORIZED);
        assertRequest(TOKEN, 2);

        ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 3);
    }

    /** Rejects malformed JSON, then authenticates the same token at the same URL after repairing its response. */
    @Test
    @OperateOnDeployment(NAME)
    public void testMalformedJsonAndRecovery(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 1);

        ENDPOINT.respond("/introspect", SC_OK, "{\"active\":true,");
        makeCallWithTokenAuthn(TokenRealmTestSupport.principalUrl(deploymentUrl), TOKEN, SC_INTERNAL_SERVER_ERROR);
        assertRequest(TOKEN, 2);

        ENDPOINT.respond("/introspect", SC_OK, ACTIVE_RESPONSE);
        assertActive(deploymentUrl, TOKEN);
        assertRequest(TOKEN, 3);
    }

    private static void assertActive(URL deploymentUrl, String token) throws Exception {
        TokenRealmTestSupport.assertPrincipal(deploymentUrl, token, PRINCIPAL);
    }

    private static void assertRequest(String token, int count) {
        IntrospectionTestSupport.assertRequest(ENDPOINT, token, count);
    }

    /** Starts independent ordinary and stoppable HTTP introspection listeners. */
    static class EndpointSetupTask extends TokenEndpointSetupTask {
        @Override
        protected void startEndpoints(String host) throws Exception {
            start(ENDPOINT, host, null);
            start(UNAVAILABLE_ENDPOINT, host, null);
        }
    }

    /**
     * Configures default and sub-principal introspection realms, a stoppable endpoint and group-to-role bearer
     * authentication.
     */
    static class ElytronSetupTask extends AbstractElytronSetupTask {
        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();
            elements.add(TokenRealm.builder(NAME)
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(CLIENT_ID).withClientSecret(CLIENT_SECRET)
                            .withIntrospectionUrl(ENDPOINT.url("/introspect")).build())
                    .build());
            elements.add(TokenRealm.builder(CUSTOM_PRINCIPAL_REALM).withPrincipalClaim("sub")
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(CLIENT_ID).withClientSecret(CLIENT_SECRET)
                            .withIntrospectionUrl(ENDPOINT.url("/introspect")).build()).build());
            elements.add(TokenRealm.builder(UNAVAILABLE_REALM)
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(CLIENT_ID).withClientSecret(CLIENT_SECRET)
                            .withIntrospectionUrl(UNAVAILABLE_ENDPOINT.url("/introspect")).build()).build());
            TokenRealmTestSupport.addHttpAuthentication(elements, UNAVAILABLE_REALM);
            TokenRealmTestSupport.addHttpAuthentication(elements, CUSTOM_PRINCIPAL_REALM);
            TokenRealmTestSupport.addHttpAuthentication(elements, NAME);
            return elements.toArray(new ConfigurableElement[0]);
        }
    }
}
