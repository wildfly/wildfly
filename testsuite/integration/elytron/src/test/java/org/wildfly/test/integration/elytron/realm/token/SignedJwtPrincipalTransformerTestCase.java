/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;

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
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        StabilityServerSetupSnapshotRestoreTasks.Community.class,
        SignedJwtPrincipalTransformerTestCase.ServerSetupTask.class
})
public class SignedJwtPrincipalTransformerTestCase {

    private static final String NAME = "signed-jwt-principal-transformer";
    private static KeyPair signingKeys;

    @Deployment
    public static WebArchive deployment() {
        return SignedJwtTokenRealmTestCase.deployment(NAME);
    }

    @Test
    public void testPrincipalTransformation(@ArquillianResource URL deploymentUrl) throws Exception {
        String token = SignedJwtTokenRealmTestCase.createSignedJwt(signingKeys.getPrivate());
        assertEquals("signed-user", makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl),
                token, SC_OK));
    }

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
                            .withPublicKey(SignedJwtTokenRealmTestCase.publicKeyPem(signingKeys.getPublic()))
                            .withIssuer(SignedJwtTokenRealmTestCase.ISSUER)
                            .withAudience(SignedJwtTokenRealmTestCase.AUDIENCE).build())
                    .build());
            SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, NAME);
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
