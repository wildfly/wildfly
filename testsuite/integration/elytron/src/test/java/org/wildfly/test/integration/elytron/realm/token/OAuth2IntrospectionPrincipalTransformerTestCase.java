/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;

import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.arquillian.api.ServerSetupTask;
import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.test.integration.security.common.CoreUtils;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.RegexPrincipalTransformer;
import org.wildfly.test.security.common.elytron.TokenRealm;
import org.wildfly.test.stabilitylevel.StabilityServerSetupSnapshotRestoreTasks;

/**
 * Application-visible introspection principal transformation, requiring Community stability.
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        StabilityServerSetupSnapshotRestoreTasks.Community.class,
        OAuth2IntrospectionPrincipalTransformerTestCase.EndpointSetupTask.class,
        OAuth2IntrospectionPrincipalTransformerTestCase.ElytronSetupTask.class
})
public class OAuth2IntrospectionPrincipalTransformerTestCase {

    private static final String NAME = "oauth2-introspection-principal-transformer";
    private static final OAuth2IntrospectionTokenRealmTestCase.Endpoint ENDPOINT =
            new OAuth2IntrospectionTokenRealmTestCase.Endpoint();

    @Deployment
    public static WebArchive deployment() {
        return SignedJwtTokenRealmTestCase.deployment(NAME);
    }

    @Test
    public void testPrincipalTransformation(@ArquillianResource URL deploymentUrl) throws Exception {
        assertEquals("introspected-user", makeCallWithTokenAuthn(SignedJwtTokenRealmTestCase.principalUrl(deploymentUrl),
                OAuth2IntrospectionTokenRealmTestCase.TOKEN, SC_OK));
        OAuth2IntrospectionTokenRealmTestCase.assertRequest(ENDPOINT, OAuth2IntrospectionTokenRealmTestCase.TOKEN, 1);
    }

    static class EndpointSetupTask implements ServerSetupTask {
        @Override
        public void setup(ManagementClient managementClient, String containerId) throws Exception {
            try {
                ENDPOINT.start(CoreUtils.stripSquareBrackets(managementClient.getMgmtAddress()));
            } catch (Exception | Error e) {
                ENDPOINT.stop();
                throw e;
            }
        }

        @Override
        public void tearDown(ManagementClient managementClient, String containerId) {
            ENDPOINT.stop();
        }
    }

    static class ElytronSetupTask extends AbstractElytronSetupTask {
        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();
            elements.add(RegexPrincipalTransformer.builder(NAME)
                    .withPattern("(.*)@wildfly\\.org").withReplacement("$1").build());
            elements.add(TokenRealm.builder(NAME).withPrincipalTransformer(NAME)
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(OAuth2IntrospectionTokenRealmTestCase.CLIENT_ID)
                            .withClientSecret(OAuth2IntrospectionTokenRealmTestCase.CLIENT_SECRET)
                            .withIntrospectionUrl(ENDPOINT.url()).build()).build());
            SignedJwtTokenRealmTestCase.addHttpAuthentication(elements, NAME);
            return elements.toArray(new ConfigurableElement[0]);
        }
    }
}
