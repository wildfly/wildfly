/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.apache.http.HttpStatus.SC_OK;

import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.RegexPrincipalTransformer;
import org.wildfly.test.security.common.elytron.TokenRealm;
import org.wildfly.test.stabilitylevel.StabilityServerSetupSnapshotRestoreTasks;

/**
 * Application-visible introspection principal transformation, requiring Community stability.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        // Community is required for the token-realm principal-transformer attribute.
        StabilityServerSetupSnapshotRestoreTasks.Community.class,
        OAuth2IntrospectionPrincipalTransformerTestCase.EndpointSetupTask.class,
        OAuth2IntrospectionPrincipalTransformerTestCase.ElytronSetupTask.class
})
public class OAuth2IntrospectionPrincipalTransformerTestCase {

    private static final String NAME = "oauth2-introspection-principal-transformer";
    private static final TokenEndpoint ENDPOINT = new TokenEndpoint();

    /** Active introspection authentication with the suffix-removing principal transformer. */
    @Deployment
    public static WebArchive deployment() {
        return TokenRealmTestSupport.deployment(NAME);
    }

    /** Transforms the active introspection response's principal into the principal visible to the application. */
    @Test
    public void testPrincipalTransformation(@ArquillianResource URL deploymentUrl) throws Exception {
        ENDPOINT.respond("/introspect", SC_OK, IntrospectionTestSupport.ACTIVE_RESPONSE);
        TokenRealmTestSupport.assertPrincipal(deploymentUrl, IntrospectionTestSupport.TOKEN, "introspected-user");
        IntrospectionTestSupport.assertRequest(ENDPOINT, IntrospectionTestSupport.TOKEN, 1);
    }

    @After
    public void verifyEndpoint() {
        try {
            ENDPOINT.assertConfigured();
        } finally {
            ENDPOINT.reset();
        }
    }

    /** Starts an isolated HTTP introspection endpoint with explicitly selected responses. */
    static class EndpointSetupTask extends TokenEndpointSetupTask {
        @Override
        protected void startEndpoints(String host) throws Exception {
            start(ENDPOINT, host, null);
        }
    }

    /** Configures introspection with a suffix-removing principal-transformer and HTTP bearer authentication. */
    static class ElytronSetupTask extends AbstractElytronSetupTask {
        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();
            elements.add(RegexPrincipalTransformer.builder(NAME)
                    .withPattern("(.*)@wildfly\\.org").withReplacement("$1").build());
            elements.add(TokenRealm.builder(NAME).withPrincipalTransformer(NAME)
                    .withOauth2Introspection(TokenRealm.oauth2IntrospectionBuilder()
                            .withClientId(IntrospectionTestSupport.CLIENT_ID)
                            .withClientSecret(IntrospectionTestSupport.CLIENT_SECRET)
                            .withIntrospectionUrl(ENDPOINT.url("/introspect")).build()).build());
            TokenRealmTestSupport.addHttpAuthentication(elements, NAME);
            return elements.toArray(new ConfigurableElement[0]);
        }
    }
}
