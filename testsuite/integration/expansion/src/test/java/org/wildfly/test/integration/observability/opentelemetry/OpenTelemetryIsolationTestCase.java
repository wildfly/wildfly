/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.observability.opentelemetry;

import java.net.MalformedURLException;
import java.util.List;
import java.util.Objects;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.core.Response;
import org.arquillian.testcontainers.api.TestcontainersRequired;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.test.shared.CdiUtils;
import org.jboss.as.test.shared.observability.setuptasks.OpenTelemetryWithCollectorSetupTask;
import org.jboss.as.test.shared.observability.signals.PrometheusMetric;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.wildfly.test.integration.observability.JaxRsActivator;
import org.wildfly.test.integration.observability.opentelemetry.application.OtelIsolationResource;

/**
 * Verifies that two deployments can use the same OpenTelemetry metric name without sharing measurements,
 * and that a metric created by one deployment is not exported under the other's job label.
 */
@RunAsClient
@ServerSetup(OpenTelemetryWithCollectorSetupTask.class)
@TestcontainersRequired
public class OpenTelemetryIsolationTestCase extends BaseOpenTelemetryTest {
    private static final String SERVICE_ONE = "otel-isolation-one";
    private static final String SERVICE_TWO = "otel-isolation-two";

    /**
     * Deploys the first application with its own OpenTelemetry SDK configuration.
     *
     * @return the first test WAR
     */
    @Deployment(name = SERVICE_ONE, order = 1, testable = false)
    public static WebArchive createDeployment1() {
        return buildArchive(SERVICE_ONE, "one");
    }

    /**
     * Deploys the second application with its own OpenTelemetry SDK configuration.
     *
     * @return the second test WAR
     */
    @Deployment(name = SERVICE_TWO, order = 2, testable = false)
    public static WebArchive createDeployment2() {
        return buildArchive(SERVICE_TWO, "two");
    }

    /**
     * Generates different counts in each WAR and checks that each exported series belongs only to its WAR.
     *
     * @throws MalformedURLException if the test server URL is invalid
     * @throws InterruptedException if collector polling is interrupted
     */
    @Test
    public void metricsAreIsolated() throws MalformedURLException, InterruptedException {
        try (Client client = ClientBuilder.newClient()) {
            makeRequests(client, SERVICE_ONE, "one", 3);
            makeRequests(client, SERVICE_TWO, "two", 5);
        }

        otelCollector.assertMetrics(metrics -> {
            assertMetric(metrics, "otel_isolation_shared_total", SERVICE_ONE, 3);
            assertMetric(metrics, "otel_isolation_shared_total", SERVICE_TWO, 5);
            assertMetric(metrics, "otel_isolation_one_total", SERVICE_ONE, 3);
            assertMetric(metrics, "otel_isolation_two_total", SERVICE_TWO, 5);
            Assertions.assertTrue(metrics.stream().noneMatch(metric ->
                    Objects.equals(metric.getKey(), "otel_isolation_one_total")
                            && Objects.equals(metric.getTags().get("job"), SERVICE_TWO + ".war")),
                    "The first deployment's metric leaked into the second deployment");
            Assertions.assertTrue(metrics.stream().noneMatch(metric ->
                    Objects.equals(metric.getKey(), "otel_isolation_two_total")
                            && Objects.equals(metric.getTags().get("job"), SERVICE_ONE + ".war")),
                    "The second deployment's metric leaked into the first deployment");
        });
    }

    /**
     * Builds a WAR with a distinct service marker and a short metric export interval for collector assertions.
     *
     * @param deploymentName the archive name
     * @param service the service marker used to name its private counter
     * @return the test WAR
     */
    private static WebArchive buildArchive(String deploymentName, String service) {
        String config = "otel.sdk.disabled=false\n"
                + "otel.metric.export.interval=2000\n"
                + "test.service=" + service + "\n";
        return ShrinkWrap.create(WebArchive.class, deploymentName + ".war")
                .addClasses(JaxRsActivator.class, OtelIsolationResource.class)
                .addAsManifestResource(new StringAsset(config), "microprofile-config.properties")
                .addAsWebInfResource(CdiUtils.createBeansXml(), "beans.xml");
    }

    /**
     * Records a known number of requests in one deployment before inspecting its exported metrics.
     *
     * @param client the JAX-RS client
     * @param deploymentName the target deployment
     * @param service the expected response marker
     * @param count the number of measurements to record
     * @throws MalformedURLException if the test server URL is invalid
     */
    private void makeRequests(Client client, String deploymentName, String service, int count)
            throws MalformedURLException {
        for (int i = 0; i < count; i++) {
            try (Response response = client.target(getDeploymentUrl(deploymentName)).request().get()) {
                Assertions.assertEquals(Response.Status.OK.getStatusCode(), response.getStatus());
                Assertions.assertEquals(service, response.readEntity(String.class));
            }
        }
    }

    /**
     * Confirms that a metric has the expected value under the requested deployment's job label.
     *
     * @param metrics the collector's current metrics
     * @param name the exported counter name
     * @param deploymentName the expected deployment
     * @param expectedCount the expected counter value
     */
    private static void assertMetric(List<PrometheusMetric> metrics, String name, String deploymentName,
                                     int expectedCount) {
        PrometheusMetric metric = metrics.stream()
                .filter(candidate -> Objects.equals(candidate.getKey(), name)
                        && Objects.equals(candidate.getTags().get("job"), deploymentName + ".war"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing " + name + " for " + deploymentName));
        Assertions.assertEquals(Integer.toString(expectedCount), metric.getValue());
    }
}
