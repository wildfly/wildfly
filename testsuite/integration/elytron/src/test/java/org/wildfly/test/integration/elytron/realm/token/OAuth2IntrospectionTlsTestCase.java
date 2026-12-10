/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static jakarta.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.wildfly.test.integration.elytron.realm.token.OAuth2IntrospectionTokenRealmTestCase.CLIENT_ID;
import static org.wildfly.test.integration.elytron.realm.token.OAuth2IntrospectionTokenRealmTestCase.CLIENT_SECRET;
import static org.wildfly.test.integration.elytron.realm.token.OAuth2IntrospectionTokenRealmTestCase.PRINCIPAL;
import static org.wildfly.test.integration.elytron.realm.token.OAuth2IntrospectionTokenRealmTestCase.TOKEN;
import static org.wildfly.test.integration.elytron.realm.token.OAuth2IntrospectionTokenRealmTestCase.assertRequest;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.security.auth.x500.X500Principal;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.OperateOnDeployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.arquillian.api.ServerSetupTask;
import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.arquillian.setup.SnapshotServerSetupTask;
import org.jboss.as.test.integration.security.common.CoreUtils;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.security.x500.GeneralName;
import org.wildfly.security.x500.cert.SelfSignedX509CertificateAndSigningKey;
import org.wildfly.security.x500.cert.SubjectAlternativeNamesExtension;
import org.wildfly.test.integration.elytron.realm.token.OAuth2IntrospectionTokenRealmTestCase.Endpoint;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.CredentialReference;
import org.wildfly.test.security.common.elytron.SimpleClientSslContext;
import org.wildfly.test.security.common.elytron.SimpleKeyStore;
import org.wildfly.test.security.common.elytron.SimpleTrustManager;
import org.wildfly.test.security.common.elytron.TokenRealm;

/**
 * Trust and hostname policy for HTTPS introspection by the installed validator.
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
    private static final Endpoint TRUSTED = new Endpoint();
    private static final Endpoint UNTRUSTED = new Endpoint();
    private static final Endpoint MISMATCH = new Endpoint();
    private static Path directory;

    @ArquillianResource
    @OperateOnDeployment(NAME)
    private URL trustedDeploymentUrl;

    @Deployment(name = NAME)
    public static WebArchive deployment() {
        return SignedJwtTokenRealmTestCase.deployment(NAME);
    }

    @Deployment(name = UNTRUSTED_REALM)
    public static WebArchive untrustedDeployment() {
        return SignedJwtTokenRealmTestCase.deployment(UNTRUSTED_REALM);
    }

    @Deployment(name = HOSTNAME_REALM)
    public static WebArchive hostnameDeployment() {
        return SignedJwtTokenRealmTestCase.deployment(HOSTNAME_REALM);
    }

    @Deployment(name = ANY_HOSTNAME_REALM)
    public static WebArchive anyHostnameDeployment() {
        return SignedJwtTokenRealmTestCase.deployment(ANY_HOSTNAME_REALM);
    }

    @Deployment(name = ANY_UNTRUSTED_REALM)
    public static WebArchive anyUntrustedDeployment() {
        return SignedJwtTokenRealmTestCase.deployment(ANY_UNTRUSTED_REALM);
    }

    @Before
    @After
    public void resetEndpoints() {
        TRUSTED.reset();
        UNTRUSTED.reset();
        MISMATCH.reset();
    }

    @Test
    @OperateOnDeployment(NAME)
    public void testTrustedTls(@ArquillianResource URL deploymentUrl) throws Exception {
        assertPrincipal(deploymentUrl, TRUSTED);
    }

    @Test
    @OperateOnDeployment(UNTRUSTED_REALM)
    public void testUntrustedCertificate(@ArquillianResource URL deploymentUrl) throws Exception {
        assertPrincipal(trustedDeploymentUrl, TRUSTED);
        assertTlsRejected(deploymentUrl, UNTRUSTED);
    }

    @Test
    @OperateOnDeployment(HOSTNAME_REALM)
    public void testHostnameMismatch(@ArquillianResource URL deploymentUrl) throws Exception {
        assertPrincipal(trustedDeploymentUrl, TRUSTED);
        assertTlsRejected(deploymentUrl, MISMATCH);
    }

    @Test
    @OperateOnDeployment(ANY_HOSTNAME_REALM)
    public void testAnyHostnamePolicy(@ArquillianResource URL deploymentUrl) throws Exception {
        assertPrincipal(trustedDeploymentUrl, TRUSTED);
        assertPrincipal(deploymentUrl, MISMATCH);
    }

    @Test
    @OperateOnDeployment(ANY_UNTRUSTED_REALM)
    public void testAnyHostnamePolicyRetainsTrust(@ArquillianResource URL deploymentUrl) throws Exception {
        assertPrincipal(trustedDeploymentUrl, TRUSTED);
        assertTlsRejected(deploymentUrl, UNTRUSTED);
    }

    private static void assertPrincipal(URL deploymentUrl, Endpoint endpoint) throws Exception {
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), TOKEN, SC_OK));
        assertRequest(endpoint, TOKEN, 1);
        assertTrue("HTTPS must reach the selected listener", endpoint.tlsAttempts.get() > 0);
    }

    private static void assertTlsRejected(URL deploymentUrl, Endpoint endpoint) throws Exception {
        // Introspection transport failure is realm-unavailable, exposed as HTTP 500 by this mechanism.
        makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl), TOKEN, SC_INTERNAL_SERVER_ERROR);
        assertTrue("Rejection must follow a TLS connection attempt", endpoint.tlsAttempts.get() > 0);
        assertEquals("Rejected TLS must not send an introspection request", 0, endpoint.requestCount());
    }

    static class EndpointSetupTask implements ServerSetupTask {
        @Override
        public void setup(ManagementClient managementClient, String containerId) throws Exception {
            try {
                String host = CoreUtils.stripSquareBrackets(managementClient.getMgmtAddress());
                directory = Files.createTempDirectory(Path.of("target"), NAME + "-").toAbsolutePath();
                SelfSignedX509CertificateAndSigningKey trusted = identity(new GeneralName.IPAddress(host));
                SelfSignedX509CertificateAndSigningKey untrusted = identity(new GeneralName.IPAddress(host));
                SelfSignedX509CertificateAndSigningKey mismatch = identity(new GeneralName.DNSName("unrelated.wildfly.test"));
                KeyStore trust = KeyStore.getInstance("PKCS12");
                trust.load(null, null);
                trust.setCertificateEntry("trusted", trusted.getSelfSignedCertificate());
                trust.setCertificateEntry("mismatched-host", mismatch.getSelfSignedCertificate());
                try (var out = Files.newOutputStream(directory.resolve("trust.p12"))) {
                    trust.store(out, PASSWORD.toCharArray());
                }
                TRUSTED.start(host, serverContext(trusted));
                UNTRUSTED.start(host, serverContext(untrusted));
                MISMATCH.start(host, serverContext(mismatch));
            } catch (Exception | Error e) {
                cleanup();
                throw e;
            }
        }

        @Override
        public void tearDown(ManagementClient managementClient, String containerId) throws Exception {
            cleanup();
        }

        private static SelfSignedX509CertificateAndSigningKey identity(GeneralName alternativeName) {
            ZonedDateTime now = ZonedDateTime.now();
            return SelfSignedX509CertificateAndSigningKey.builder()
                    .setDn(new X500Principal("CN=Introspection test endpoint"))
                    .setKeyAlgorithmName("RSA").setKeySize(2048).setSignatureAlgorithmName("SHA256withRSA")
                    .setNotValidBefore(now.minusDays(1)).setNotValidAfter(now.plusDays(30))
                    .addExtension(new SubjectAlternativeNamesExtension(false, List.of(alternativeName))).build();
        }

        private static SSLContext serverContext(SelfSignedX509CertificateAndSigningKey identity) throws Exception {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(null, null);
            keys.setKeyEntry("server", identity.getSigningKey(), PASSWORD.toCharArray(),
                    new X509Certificate[] { identity.getSelfSignedCertificate() });
            KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(keys, PASSWORD.toCharArray());
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            return context;
        }

        private static void cleanup() throws Exception {
            try {
                TRUSTED.stop();
                UNTRUSTED.stop();
                MISMATCH.stop();
            } finally {
                if (directory != null) {
                    Files.deleteIfExists(directory.resolve("trust.p12"));
                    Files.deleteIfExists(directory);
                    directory = null;
                }
            }
        }
    }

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

        private static void addRealm(List<ConfigurableElement> elements, String name, Endpoint endpoint, String policy) {
            elements.add(TokenRealm.builder(name)
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(CLIENT_ID).withClientSecret(CLIENT_SECRET)
                            .withIntrospectionUrl(endpoint.url()).withClientSslContext(NAME)
                            .withHostNameVerificationPolicy(policy).build()).build());
            SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, name);
        }
    }
}
