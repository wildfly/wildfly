/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm;

import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.arquillian.setup.SnapshotServerSetupTask;
import org.jboss.as.controller.client.ModelControllerClient;
import org.jboss.as.test.integration.security.common.Utils;
import org.jboss.as.test.integration.security.common.servlets.PrincipalPrintingServlet;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.MechanismConfiguration;
import org.wildfly.test.security.common.elytron.SimpleHttpAuthenticationFactory;
import org.wildfly.test.security.common.elytron.SimpleSecurityDomain;
import org.wildfly.test.security.common.elytron.TokenRealm;
import org.wildfly.test.undertow.common.UndertowApplicationSecurityDomain;

/**
 * Signed JWT authentication through a management-configured token realm.
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        SnapshotServerSetupTask.class,
        SignedJwtTokenRealmTestCase.ServerSetupTask.class
})
public class SignedJwtTokenRealmTestCase {

    private static final String NAME = "signed-jwt-token-realm";
    private static final String PRINCIPAL = "signed-user@wildfly.org";
    private static final String ISSUER = "issuer.wildfly.org";
    private static final String AUDIENCE = "signed-jwt-application";
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

    private static KeyPair signingKeys;

    @Deployment
    public static WebArchive deployment() {
        return ShrinkWrap.create(WebArchive.class, NAME + ".war")
                .addClass(PrincipalPrintingServlet.class)
                .addAsWebInfResource(SignedJwtTokenRealmTestCase.class.getPackage(), "token-realm-web.xml", "web.xml")
                .addAsWebInfResource(Utils.getJBossWebXmlAsset(NAME), "jboss-web.xml");
    }

    @Test
    public void testPemSignature(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = new URL(deploymentUrl.toExternalForm() + PrincipalPrintingServlet.SERVLET_PATH.substring(1));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, createSignedJwt(), SC_OK));
    }

    private static String createSignedJwt() throws Exception {
        String header = "{\"alg\":\"RS256\",\"typ\":\"JWT\"}";
        String claims = "{\"username\":\"" + PRINCIPAL + "\",\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE
                + "\",\"exp\":" + (Instant.now().getEpochSecond() + 3600) + ",\"groups\":[\"userA\"]}";
        String signingInput = BASE64_URL.encodeToString(header.getBytes(StandardCharsets.UTF_8)) + "."
                + BASE64_URL.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signingKeys.getPrivate());
        signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + BASE64_URL.encodeToString(signature.sign());
    }

    static class ServerSetupTask extends AbstractElytronSetupTask {

        @Override
        protected void setup(ModelControllerClient client) throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            signingKeys = generator.generateKeyPair();
            super.setup(client);
        }

        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            String publicKey = "-----BEGIN PUBLIC KEY-----\n"
                    + Base64.getMimeEncoder(64, new byte[] { '\n' }).encodeToString(signingKeys.getPublic().getEncoded())
                    + "\n-----END PUBLIC KEY-----";
            return new ConfigurableElement[] {
                    TokenRealm.builder(NAME)
                            .withJwt(TokenRealm.jwtBuilder().withPublicKey(publicKey).withIssuer(ISSUER)
                                    .withAudience(AUDIENCE).build())
                            .build(),
                    SimpleSecurityDomain.builder().withName(NAME)
                            .withDefaultRealm(NAME)
                            .withPermissionMapper("default-permission-mapper")
                            .withRealms(SimpleSecurityDomain.SecurityDomainRealm.builder().withRealm(NAME)
                                    .withRoleDecoder("groups-to-roles").build())
                            .build(),
                    SimpleHttpAuthenticationFactory.builder().withName(NAME)
                            .withHttpServerMechanismFactory("global")
                            .withSecurityDomain(NAME)
                            .addMechanismConfiguration(MechanismConfiguration.builder()
                                    .withMechanismName("BEARER_TOKEN").build())
                            .build(),
                    UndertowApplicationSecurityDomain.builder().withName(NAME).httpAuthenticationFactory(NAME).build()
            };
        }

        @Override
        protected void tearDown(ModelControllerClient client) throws Exception {
            try {
                super.tearDown(client);
            } finally {
                signingKeys = null;
            }
        }
    }
}
