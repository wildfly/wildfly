/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.test.preview.management;

import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.OUTCOME;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.SUCCESS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.controller.PathAddress;
import org.jboss.as.controller.operations.common.Util;
import org.jboss.as.test.shared.TestSuiteEnvironment;
import org.jboss.as.test.shared.util.AssumeTestGroupUtil;
import org.jboss.dmr.ModelNode;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Verifies that WildFly Preview serves the halOP management console at {@code /halop} on the HTTP management
 * interface, without authentication, while the classic console at {@code /console} stays unchanged.
 */
@RunWith(Arquillian.class)
@RunAsClient
public class HalOpConsoleTestCase {

    private static final String HALOP_ASSETS = "/halop/assets/";
    private static final String LOCATION = "Location";

    @ArquillianResource
    private ManagementClient managementClient;

    @Deployment
    public static WebArchive createDeployment() {
        return AssumeTestGroupUtil.emptyWar();
    }

    @Test
    public void testSubsystemPresent() throws IOException {
        ModelNode op = Util.createEmptyOperation("read-resource", PathAddress.pathAddress("subsystem", "halop"));
        ModelNode response = managementClient.getControllerClient().execute(op);
        assertEquals(response.toString(), SUCCESS, response.get(OUTCOME).asString());
    }

    @Test
    public void testIndexServedWithoutAuthentication() throws IOException {
        HttpURLConnection connection = get("/halop/");
        assertEquals(HttpURLConnection.HTTP_OK, connection.getResponseCode());
        assertTrue(body(connection).contains(HALOP_ASSETS));
    }

    @Test
    public void testIndexHtmlRedirectsToContextRoot() throws IOException {
        HttpURLConnection connection = get("/halop/index.html");
        assertEquals(HttpURLConnection.HTTP_MOVED_TEMP, connection.getResponseCode());
        assertEquals("/halop/", connection.getHeaderField(LOCATION));
    }

    @Test
    public void testClientRouteServesIndex() throws IOException {
        HttpURLConnection connection = get("/halop/deployments");
        assertEquals(HttpURLConnection.HTTP_OK, connection.getResponseCode());
        assertTrue(body(connection).contains(HALOP_ASSETS));
    }

    @Test
    public void testClassicConsoleUnchanged() throws IOException {
        HttpURLConnection connection = get("/");
        assertEquals(HttpURLConnection.HTTP_MOVED_TEMP, connection.getResponseCode());
        assertEquals("/console/index.html", connection.getHeaderField(LOCATION));
    }

    /** Sends an unauthenticated GET to the management interface without following redirects. */
    private static HttpURLConnection get(String path) throws IOException {
        URL url = new URL("http://" + TestSuiteEnvironment.getServerAddress() + ":"
                + TestSuiteEnvironment.getServerPort() + path);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("GET");
        connection.connect();
        return connection;
    }

    private static String body(HttpURLConnection connection) throws IOException {
        try (InputStream in = connection.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
