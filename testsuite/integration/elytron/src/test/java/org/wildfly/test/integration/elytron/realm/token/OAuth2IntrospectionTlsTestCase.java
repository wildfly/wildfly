/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.apache.http.HttpStatus.SC_INTERNAL_SERVER_ERROR;
import static org.apache.http.HttpStatus.SC_OK;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.CLIENT_ID;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.CLIENT_SECRET;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.PRINCIPAL;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.TOKEN;
import static org.wildfly.test.integration.elytron.realm.token.IntrospectionTestSupport.assertRequest;

import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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
import org.wildfly.security.x500.GeneralName;
import org.wildfly.security.x500.cert.SelfSignedX509CertificateAndSigningKey;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.CredentialReference;
import org.wildfly.test.security.common.elytron.SimpleClientSslContext;
import org.wildfly.test.security.common.elytron.SimpleKeyStore;
import org.wildfly.test.security.common.elytron.SimpleTrustManager;
import org.wildfly.test.security.common.elytron.TokenRealm;

/**
 * Trust and hostname policy for HTTPS introspection by the installed validator.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        SnapshotServerSetupTask.class,
        OAuth2IntrospectionTlsTestCase.EndpointSetupTask.class,
        OAuth2IntrospectionTlsTestCase.ElytronSetupTask.class
})
public class OAuth2IntrospectionTlsTestCase {

    private static final String NAME = "oauth2-introspection-tls";
    private static final String UNTRUSTED_REALM = NAME + "-untrusted";
    private static final String HOSTNAME_REALM = NAME + "-hostname";
    private static final String ANY_HOSTNAME_REALM = NAME + "-any-hostname";
    private static final String ANY_UNTRUSTED_REALM = NAME + "-any-untrusted";
    private static final String PASSWORD = "test-password";
    private static final TokenEndpoint TRUSTED = new TokenEndpoint();
    private static final TokenEndpoint UNTRUSTED = new TokenEndpoint();
    private static final TokenEndpoint MISMATCH = new TokenEndpoint();
    private static Path directory;

    @ArquillianResource
    @OperateOnDeployment(NAME)
    private URL trustedDeploymentUrl;

    /** Trusted matching-host introspection under DEFAULT; also the successful control for negative cases. */
    @Deployment(name = NAME)
    public static WebArchive deployment() {
        return TokenRealmTestSupport.deployment(NAME);
    }

    /** Untrusted HTTPS introspection under DEFAULT to isolate certificate-trust rejection. */
    @Deployment(name = UNTRUSTED_REALM)
    public static WebArchive untrustedDeployment() {
        return TokenRealmTestSupport.deployment(UNTRUSTED_REALM);
    }

    /** Trusted mismatched-host introspection under DEFAULT to isolate hostname rejection. */
    @Deployment(name = HOSTNAME_REALM)
    public static WebArchive hostnameDeployment() {
        return TokenRealmTestSupport.deployment(HOSTNAME_REALM);
    }

    /** The trusted mismatched-host endpoint under ANY to verify hostname-policy relaxation. */
    @Deployment(name = ANY_HOSTNAME_REALM)
    public static WebArchive anyHostnameDeployment() {
        return TokenRealmTestSupport.deployment(ANY_HOSTNAME_REALM);
    }

    /** The untrusted endpoint under ANY to verify that certificate trust remains enforced. */
    @Deployment(name = ANY_UNTRUSTED_REALM)
    public static WebArchive anyUntrustedDeployment() {
        return TokenRealmTestSupport.deployment(ANY_UNTRUSTED_REALM);
    }

    @Before
    public void resetEndpoints() {
        TRUSTED.reset();
        UNTRUSTED.reset();
        MISMATCH.reset();
    }

    @After
    public void verifyEndpoints() {
        try {
            TRUSTED.assertConfigured();
            UNTRUSTED.assertConfigured();
            MISMATCH.assertConfigured();
        } finally {
            resetEndpoints();
        }
    }

    /** Authenticates through the configured client SSL context against a trusted matching-host HTTPS endpoint. */
    @Test
    @OperateOnDeployment(NAME)
    public void testTrustedTls(@ArquillianResource URL deploymentUrl) throws Exception {
        TRUSTED.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        assertPrincipal(deploymentUrl, TRUSTED);
    }

    /** Rejects an untrusted server certificate before sending HTTP, after a trusted TLS control. */
    @Test
    @OperateOnDeployment(UNTRUSTED_REALM)
    public void testUntrustedCertificate(@ArquillianResource URL deploymentUrl) throws Exception {
        TRUSTED.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        UNTRUSTED.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        assertPrincipal(trustedDeploymentUrl, TRUSTED);
        assertTlsRejected(deploymentUrl, UNTRUSTED);
    }

    /** Rejects a trusted certificate with the wrong hostname under DEFAULT without sending HTTP. */
    @Test
    @OperateOnDeployment(HOSTNAME_REALM)
    public void testHostnameMismatch(@ArquillianResource URL deploymentUrl) throws Exception {
        TRUSTED.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        MISMATCH.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        assertPrincipal(trustedDeploymentUrl, TRUSTED);
        assertTlsRejected(deploymentUrl, MISMATCH);
    }

    /** Accepts a trusted mismatched-host certificate when hostname verification is explicitly ANY. */
    @Test
    @OperateOnDeployment(ANY_HOSTNAME_REALM)
    public void testAnyHostnamePolicy(@ArquillianResource URL deploymentUrl) throws Exception {
        TRUSTED.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        MISMATCH.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        assertPrincipal(trustedDeploymentUrl, TRUSTED);
        assertPrincipal(deploymentUrl, MISMATCH);
    }

    /** Retains certificate-trust rejection when hostname verification is ANY. */
    @Test
    @OperateOnDeployment(ANY_UNTRUSTED_REALM)
    public void testAnyHostnamePolicyRetainsTrust(@ArquillianResource URL deploymentUrl) throws Exception {
        TRUSTED.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        UNTRUSTED.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        assertPrincipal(trustedDeploymentUrl, TRUSTED);
        assertTlsRejected(deploymentUrl, UNTRUSTED);
    }

    private static void assertPrincipal(URL deploymentUrl, TokenEndpoint endpoint) throws Exception {
        TokenRealmTestSupport.assertPrincipal(deploymentUrl, TOKEN, PRINCIPAL);
        assertRequest(endpoint, TOKEN, 1);
        assertTrue("HTTPS must reach the selected listener", endpoint.tlsAttemptCount() > 0);
    }

    private static void assertTlsRejected(URL deploymentUrl, TokenEndpoint endpoint) throws Exception {
        // Introspection transport failure is realm-unavailable, exposed as HTTP 500 by this mechanism.
        makeCallWithTokenAuthn(TokenRealmTestSupport.principalUrl(deploymentUrl), TOKEN, SC_INTERNAL_SERVER_ERROR);
        assertTrue("Rejection must follow a TLS connection attempt", endpoint.tlsAttemptCount() > 0);
        assertEquals("Rejected TLS must not send an introspection request", 0, endpoint.requestCount());
    }

    /** Generates trusted, untrusted and mismatched-host identities; trusts the matching and mismatched identities only. */
    static class EndpointSetupTask extends TokenEndpointSetupTask {
        @Override
        protected void startEndpoints(String host) throws Exception {
            directory = directory(NAME + "-");
            SelfSignedX509CertificateAndSigningKey trusted = TlsTestSupport.identity(new GeneralName.IPAddress(host));
            SelfSignedX509CertificateAndSigningKey untrusted = TlsTestSupport.identity(new GeneralName.IPAddress(host));
            SelfSignedX509CertificateAndSigningKey mismatch = TlsTestSupport.identity(new GeneralName.DNSName("unrelated.wildfly.test"));
            TlsTestSupport.trustStore(directory.resolve("trust.p12"), PASSWORD, trusted, mismatch);
            start(TRUSTED, host, TlsTestSupport.serverContext(trusted, PASSWORD));
            start(UNTRUSTED, host, TlsTestSupport.serverContext(untrusted, PASSWORD));
            start(MISMATCH, host, TlsTestSupport.serverContext(mismatch, PASSWORD));
        }
    }

    /** Contrasts DEFAULT and ANY hostname policies using the same trust manager and separate trust/hostname identities. */
    static class ElytronSetupTask extends AbstractElytronSetupTask {
        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();
            elements.add(SimpleKeyStore.builder().withName(NAME)
                    .withPath(org.wildfly.test.security.common.elytron.Path.builder()
                            .withPath(directory.resolve("trust.p12").toString()).build())
                    .withCredentialReference(CredentialReference.builder().withClearText(PASSWORD).build())
                    .withType("PKCS12").withRequired(true).build());
            elements.add(SimpleTrustManager.builder().withName(NAME).withKeyStore(NAME).build());
            elements.add(SimpleClientSslContext.builder().withName(NAME).withTrustManager(NAME).build());
            addRealm(elements, NAME, TRUSTED, "DEFAULT");
            addRealm(elements, UNTRUSTED_REALM, UNTRUSTED, "DEFAULT");
            addRealm(elements, HOSTNAME_REALM, MISMATCH, "DEFAULT");
            addRealm(elements, ANY_HOSTNAME_REALM, MISMATCH, "ANY");
            addRealm(elements, ANY_UNTRUSTED_REALM, UNTRUSTED, "ANY");
            return elements.toArray(new ConfigurableElement[0]);
        }

        private static void addRealm(List<ConfigurableElement> elements, String name, TokenEndpoint endpoint, String policy) {
            elements.add(TokenRealm.builder(name)
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(CLIENT_ID).withClientSecret(CLIENT_SECRET)
                            .withIntrospectionUrl(endpoint.url("/introspect")).withClientSslContext(NAME)
                            .withHostNameVerificationPolicy(policy).build()).build());
            TokenRealmTestSupport.addHttpAuthentication(elements, name);
        }
    }
}
