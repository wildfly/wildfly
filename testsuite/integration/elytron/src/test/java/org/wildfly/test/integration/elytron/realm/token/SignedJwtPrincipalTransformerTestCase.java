/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;


import java.net.URL;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.List;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.controller.client.ModelControllerClient;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.RegexPrincipalTransformer;
import org.wildfly.test.security.common.elytron.TokenRealm;
import org.wildfly.test.stabilitylevel.StabilityServerSetupSnapshotRestoreTasks;

/**
 * Application-visible JWT principal transformation, requiring Community stability.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        // Community is required for the token-realm principal-transformer attribute.
        StabilityServerSetupSnapshotRestoreTasks.Community.class,
        SignedJwtPrincipalTransformerTestCase.ServerSetupTask.class
})
public class SignedJwtPrincipalTransformerTestCase {

    private static final String NAME = "signed-jwt-principal-transformer";
    private static KeyPair signingKeys;

    /** Signed JWT authentication with the suffix-removing principal transformer. */
    @Deployment
    public static WebArchive deployment() {
        return TokenRealmTestSupport.deployment(NAME);
    }

    /** Transforms the verified signed JWT principal into the principal visible to the application. */
    @Test
    public void testPrincipalTransformation(@ArquillianResource URL deploymentUrl) throws Exception {
        String token = JwtTestSupport.signed(JwtTestSupport.header(null, null, "RS256"),
                "{\"username\":\"signed-user@wildfly.org\",\"iss\":\"" + JwtTestSupport.ISSUER
                        + "\",\"aud\":\"" + JwtTestSupport.AUDIENCE + "\",\"exp\":"
                        + (java.time.Instant.now().getEpochSecond() + 3600) + ",\"groups\":[\"userA\"]}",
                signingKeys.getPrivate(), "RS256");
        TokenRealmTestSupport.assertPrincipal(deploymentUrl, token, "signed-user");
    }

    /** Configures a PEM-verifying JWT realm whose principal-transformer removes the @wildfly.org suffix. */
    static class ServerSetupTask extends AbstractElytronSetupTask {

        @Override
        protected void setup(ModelControllerClient client) throws Exception {
            try {
                KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                generator.initialize(2048);
                signingKeys = generator.generateKeyPair();
                super.setup(client);
            } catch (Exception | Error e) {
                signingKeys = null;
                throw e;
            }
        }

        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();
            elements.add(RegexPrincipalTransformer.builder(NAME)
                    .withPattern("(.*)@wildfly\\.org").withReplacement("$1").build());
            elements.add(TokenRealm.builder(NAME)
                    .withPrincipalTransformer(NAME)
                    .withJwt(TokenRealm.jwtBuilder()
                            .withPublicKey(JwtTestSupport.publicKeyPem(signingKeys.getPublic()))
                            .withIssuer(JwtTestSupport.ISSUER)
                            .withAudience(JwtTestSupport.AUDIENCE).build())
                    .build());
            TokenRealmTestSupport.addHttpAuthentication(elements, NAME);
            return elements.toArray(new ConfigurableElement[0]);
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
