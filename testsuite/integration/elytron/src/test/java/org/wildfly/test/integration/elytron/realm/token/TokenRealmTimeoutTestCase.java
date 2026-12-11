/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.apache.http.HttpStatus.SC_INTERNAL_SERVER_ERROR;
import static org.apache.http.HttpStatus.SC_UNAUTHORIZED;
import static org.jboss.as.test.shared.CliUtils.asAbsolutePath;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.net.URL;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.OperateOnDeployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.test.integration.security.common.AbstractSystemPropertiesServerSetupTask;
import org.jboss.as.test.integration.security.common.Utils;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.security.auth.permission.LoginPermission;
import org.wildfly.security.x500.GeneralName;
import org.wildfly.security.x500.cert.SelfSignedX509CertificateAndSigningKey;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.CredentialReference;
import org.wildfly.test.security.common.elytron.MechanismConfiguration;
import org.wildfly.test.security.common.elytron.PermissionRef;
import org.wildfly.test.security.common.elytron.SimpleClientSslContext;
import org.wildfly.test.security.common.elytron.SimpleHttpAuthenticationFactory;
import org.wildfly.test.security.common.elytron.SimpleKeyStore;
import org.wildfly.test.security.common.elytron.SimplePermissionMapper;
import org.wildfly.test.security.common.elytron.SimpleSecurityDomain;
import org.wildfly.test.security.common.elytron.SimpleTrustManager;
import org.wildfly.test.security.common.elytron.TokenRealm;
import org.wildfly.test.stabilitylevel.StabilityServerSetupSnapshotRestoreTasks;
import org.wildfly.test.undertow.common.UndertowApplicationSecurityDomain;

/**
 * Tests that the Preview {@code read-timeout} attribute of the Elytron {@code token-realm} {@code oauth2-introspection} and
 * {@code jwt} validators reaches the validator at runtime.
 * <p>
 * Each test points a validator at a local mock server that is deliberately slow to respond. The {@code read-timeout} is set
 * shorter than that delay, so the validator gives up before the response arrives and the token must not be accepted. The
 * mock servers do return a perfectly valid response once the delay has elapsed, so if the timeout was not honoured the
 * token would be accepted. For the JWT validator the delay is also shorter than the 2000 ms Elytron default, so the default
 * alone would not make the token fail.
 * <p>
 * The {@code connection-timeout} attribute is not covered here, a connection timeout cannot be reliably simulated. It is
 * covered by the WildFly Core subsystem parsing and marshalling tests.
 * <p>
 * To keep the run time of the test suite low the timeouts and delays are very short and only the failure path is exercised.
 * <p>
 * A timed out JWKS request results in a 401 and a timed out introspection request in a 500 (the realm is reported as
 * unavailable). With a timeout longer than the delay both tokens are accepted with a 200.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        // Preview is required for the JWT and introspection read-timeout attributes configured below.
        StabilityServerSetupSnapshotRestoreTasks.Preview.class,
        TokenRealmTimeoutTestCase.MockServersSetupTask.class,
        TokenRealmTimeoutTestCase.AllowedJkuSetupTask.class,
        TokenRealmTimeoutTestCase.ElytronSetupTask.class
})
public class TokenRealmTimeoutTestCase {

    /** The read timeout under test, in milliseconds. */
    private static final int READ_TIMEOUT = 500;
    /** How long the mock servers wait before responding. Longer than {@link #READ_TIMEOUT}, shorter than Elytron's 2000 ms JWT default. */
    private static final int RESPONSE_DELAY = 1500;

    private static final String DEPLOYMENT_INTROSPECTION = "TokenRealmIntrospectionTimeout";
    private static final String DEPLOYMENT_JWT = "TokenRealmJwtTimeout";
    private static final String INTROSPECTION_REALM = "token_realm_introspection_timeout";
    private static final String JWT_REALM = "token_realm_jwt_timeout";

    private static final String INDEX_PAGE_CONTENT = "index page content";
    private static final String PRINCIPAL = "elytron@wildfly.org";
    private static final String ISSUER = "issuer1.wildfly.org";
    private static final String KEY_ID = "timeout-test-key";

    private static final String WORK_DIRECTORY_NAME = TokenRealmTimeoutTestCase.class.getSimpleName();
    private static final String STORE_PASSWORD = "changeit";

    /** Opaque-token introspection with a Preview read timeout shorter than the valid response delay. */
    @Deployment(name = DEPLOYMENT_INTROSPECTION)
    public static WebArchive introspectionDeployment() {
        return deployment(DEPLOYMENT_INTROSPECTION);
    }

    /** Signed JWT authentication with a Preview JWKS read timeout shorter than the valid response delay. */
    @Deployment(name = DEPLOYMENT_JWT)
    public static WebArchive jwtDeployment() {
        return deployment(DEPLOYMENT_JWT);
    }

    private static WebArchive deployment(String name) {
        return TokenRealmTestSupport.indexDeployment(name, INDEX_PAGE_CONTENT);
    }

    /** Times out a contacted introspection endpoint before its delayed valid active response can authenticate. */
    @Test
    @OperateOnDeployment(DEPLOYMENT_INTROSPECTION)
    public void testOAuth2IntrospectionReadTimeout(@ArquillianResource URL webAppUrl) throws Exception {
        MockServers.introspectionResponse();
        Utils.makeCallWithTokenAuthn(webAppUrl, "an-opaque-access-token", SC_INTERNAL_SERVER_ERROR);

        assertTrue("The introspection endpoint was never contacted.", MockServers.introspectionRequestCount() > 0);
    }

    /** Times out a contacted JWKS endpoint before its delayed valid key set can authenticate the signed token. */
    @Test
    @OperateOnDeployment(DEPLOYMENT_JWT)
    public void testJwtJkuReadTimeout(@ArquillianResource URL webAppUrl) throws Exception {
        MockServers.jwksResponse();
        Utils.makeCallWithTokenAuthn(webAppUrl, MockServers.createSignedJwt(), SC_UNAUTHORIZED);

        assertTrue("The JWKS endpoint was never contacted.", MockServers.jwksRequestCount() > 0);
    }

    /**
     * Starts the slow mock servers and generates the key material needed for the TLS one.
     */
    static class MockServersSetupTask extends TokenEndpointSetupTask {
        @Override
        protected void startEndpoints(String host) throws Exception {
            MockServers.start(this, host);
        }
    }

    @After
    public void verifyEndpoints() {
        try {
            MockServers.assertConfigured();
        } finally {
            MockServers.reset();
        }
    }

    /** Allowlists only the timeout realm's generated JWKS URL. */
    static class AllowedJkuSetupTask extends AbstractSystemPropertiesServerSetupTask {

        @Override
        protected SystemProperty[] getSystemProperties() {
            return new SystemProperty[] {
                    new DefaultSystemProperty("wildfly.elytron.jwt.allowed.jku.values." + JWT_REALM, MockServers.jwksUrl())
            };
        }
    }

    /**
     * Sets JWT and introspection read-timeout to 500 ms against valid responses delayed 1500 ms; JWT also uses
     * explicit TLS trust.
     */
    static class ElytronSetupTask extends AbstractElytronSetupTask {

        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();

            // Trust the certificate of the TLS mock server.
            elements.add(SimpleKeyStore.builder().withName(WORK_DIRECTORY_NAME + "-trust-store")
                    .withPath(org.wildfly.test.security.common.elytron.Path.builder()
                            .withPath(asAbsolutePath(MockServers.trustStoreFile())).build())
                    .withCredentialReference(CredentialReference.builder().withClearText(STORE_PASSWORD).build())
                    .withType("PKCS12")
                    .build());
            elements.add(SimpleTrustManager.builder().withName(WORK_DIRECTORY_NAME + "-trust-manager")
                    .withKeyStore(WORK_DIRECTORY_NAME + "-trust-store")
                    .build());
            elements.add(SimpleClientSslContext.builder().withName(WORK_DIRECTORY_NAME + "-ssl-context")
                    .withTrustManager(WORK_DIRECTORY_NAME + "-trust-manager")
                    .build());

            elements.add(TokenRealm.builder(INTROSPECTION_REALM)
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId("timeout-client")
                            .withClientSecret("timeout-secret")
                            .withIntrospectionUrl(MockServers.introspectionUrl())
                            .withReadTimeout(READ_TIMEOUT)
                            .build())
                    .withPrincipalClaim("sub")
                    .build());
            addSecurityElements(elements, INTROSPECTION_REALM, DEPLOYMENT_INTROSPECTION);

            elements.add(TokenRealm.builder(JWT_REALM)
                    .withJwt(TokenRealm.jwtBuilder()
                            .withIssuer(ISSUER)
                            .withClientSslContext(WORK_DIRECTORY_NAME + "-ssl-context")
                            // Hostname policy is covered separately; this realm isolates the configured read timeout.
                            .withHostNameVerificationPolicy("ANY")
                            .withReadTimeout(READ_TIMEOUT)
                            .build())
                    .withPrincipalClaim("sub")
                    .build());
            addSecurityElements(elements, JWT_REALM, DEPLOYMENT_JWT);

            return elements.toArray(new ConfigurableElement[0]);
        }

        /**
         * Adds the permission mapper, security domain, HTTP authentication factory and application security domain that
         * protect the deployment using the token realm.
         */
        private static void addSecurityElements(List<ConfigurableElement> elements, String realm, String deployment) {
            elements.add(SimplePermissionMapper.builder()
                    .withName(realm + "_permission_mapper")
                    .permissionMapping(SimplePermissionMapper.PermissionMapping.builder()
                            .withPrincipals("\"" + PRINCIPAL + "\"")
                            .withPermissions(PermissionRef.builder()
                                    .className(LoginPermission.class.getName())
                                    .build())
                            .build())
                    .build());
            elements.add(SimpleSecurityDomain.builder()
                    .withName(realm + "_domain")
                    .withDefaultRealm(realm)
                    .withPermissionMapper(realm + "_permission_mapper")
                    .withRealms(SimpleSecurityDomain.SecurityDomainRealm.builder()
                            .withRealm(realm)
                            .withRoleDecoder("groups-to-roles")
                            .build())
                    .build());
            elements.add(SimpleHttpAuthenticationFactory.builder()
                    .withName(deployment)
                    .withHttpServerMechanismFactory("global")
                    .withSecurityDomain(realm + "_domain")
                    .addMechanismConfiguration(MechanismConfiguration.builder()
                            .withMechanismName("BEARER_TOKEN")
                            .build())
                    .build());
            elements.add(UndertowApplicationSecurityDomain.builder()
                    .withName(deployment)
                    .httpAuthenticationFactory(deployment)
                    .build());
        }
    }

    /** Delayed valid responses distinguish the configured read timeout from ordinary token rejection. */
    static final class MockServers {
        private static final TokenEndpoint INTROSPECTION = new TokenEndpoint();
        private static final TokenEndpoint JWKS = new TokenEndpoint();
        private static Path trustStore;
        private static KeyPair jwtKeys;

        private MockServers() {
        }

        static void start(TokenEndpointSetupTask owner, String host) throws Exception {
            owner.own(() -> {
                jwtKeys = null;
                trustStore = null;
            });
            trustStore = owner.directory(WORK_DIRECTORY_NAME + "-").resolve("trust.p12");
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            jwtKeys = generator.generateKeyPair();
            SelfSignedX509CertificateAndSigningKey identity = TlsTestSupport.identity(new GeneralName.IPAddress(host));
            TlsTestSupport.trustStore(trustStore, STORE_PASSWORD, identity);
            owner.start(INTROSPECTION, host, null);
            owner.start(JWKS, host, TlsTestSupport.serverContext(identity, STORE_PASSWORD));
        }

        static void introspectionResponse() {
            INTROSPECTION.respond("/introspect", 200,
                    "{\"active\":true,\"sub\":\"" + PRINCIPAL + "\",\"groups\":[\"userA\"]}",
                    Duration.ofMillis(RESPONSE_DELAY));
        }

        static void jwksResponse() {
            JWKS.respond("/jwks", 200, "{\"keys\":[" + JwtTestSupport.jwk(KEY_ID, jwtKeys) + "]}",
                    Duration.ofMillis(RESPONSE_DELAY));
        }

        static int introspectionRequestCount() {
            return INTROSPECTION.requestCount();
        }

        static int jwksRequestCount() {
            return JWKS.requestCount();
        }

        static File trustStoreFile() {
            return trustStore.toFile();
        }

        static String introspectionUrl() {
            return INTROSPECTION.url("/introspect");
        }

        static String jwksUrl() {
            return JWKS.url("/jwks");
        }

        static void assertConfigured() {
            INTROSPECTION.assertConfigured();
            JWKS.assertConfigured();
        }

        static void reset() {
            INTROSPECTION.reset();
            JWKS.reset();
        }

        static String createSignedJwt() throws Exception {
            String header = JwtTestSupport.header(KEY_ID, jwksUrl(), "RS256");
            String claims = "{\"iss\":\"" + ISSUER + "\",\"sub\":\"" + PRINCIPAL
                    + "\",\"exp\":2051222399,\"groups\":[\"userA\"]}";
            return JwtTestSupport.signed(header, claims, jwtKeys.getPrivate(), "RS256");
        }
    }
}
