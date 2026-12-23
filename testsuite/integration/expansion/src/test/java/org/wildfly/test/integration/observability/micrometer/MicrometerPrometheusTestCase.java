/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.observability.micrometer;

import static org.wildfly.test.integration.observability.setuptask.PrometheusSetupTask.PROMETHEUS_REGISTRY_ADDRESS;

import java.time.Duration;
import java.util.List;

import org.awaitility.Awaitility;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.controller.client.helpers.Operations;
import org.jboss.as.test.shared.CdiUtils;
import org.jboss.as.test.shared.ServerReload;
import org.jboss.as.test.shared.TimeoutUtil;
import org.jboss.as.test.shared.observability.signals.PrometheusMetric;
import org.jboss.shrinkwrap.api.Archive;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.wildfly.test.integration.observability.JaxRsActivator;
import org.wildfly.test.integration.observability.setuptask.PrometheusSetupTask;
import org.wildfly.test.stabilitylevel.StabilityServerSetupSnapshotRestoreTasks;

@ServerSetup({StabilityServerSetupSnapshotRestoreTasks.Community.class, PrometheusSetupTask.class})
public class MicrometerPrometheusTestCase extends BaseMicrometerTest {

    @Deployment
    public static Archive<?> deploy() {
        return ShrinkWrap.create(WebArchive.class, "micrometer-prometheus.war")
                .addClasses(JaxRsActivator.class, MicrometerResource.class)
                .addAsWebInfResource(CdiUtils.createBeansXml(), "beans.xml");
    }

    @Test
    public void basicPrometheusTest() throws Exception {
        makeRequests();

        otelCollector.assertMetrics(prometheusMetrics -> {
            List<PrometheusMetric> results = otelCollector.getMetricsByName(prometheusMetrics, "demo_counter_total"); // Adjust for Prometheus naming conventions

            Assertions.assertEquals(1, results.size());
            results.forEach(r -> Assertions.assertEquals("" + REQUEST_COUNT, r.getValue()));

            Assertions.assertNotEquals(0, otelCollector.getMetricsByName(prometheusMetrics, "demo_timer_milliseconds_count").size());
        });
    }

    /**
     * Reproduces WFLY-22587: a server GC must update Micrometer's notification-driven metrics.
     */
    @Test
    public void gcMetricsAreRecorded() throws Exception {
        List<String> names = List.of("jvm_gc_memory_allocated_bytes_total", "jvm_gc_memory_promoted_bytes_total",
                              "jvm_gc_live_data_size_bytes", "jvm_gc_max_data_size_bytes", "jvm_gc_pause_seconds_count");
        Awaitility.await("Micrometer did not record the server GC metrics")
                .atMost(TimeoutUtil.adjust(Duration.ofSeconds(60)))
                .until(() -> {
                    List<PrometheusMetric> metrics = fetchPrometheusMetrics(false).stream()
                            .filter(metric -> names.contains(metric.getKey()))
                            .toList();
                    return names.stream().allMatch(name -> metrics.stream()
                                                                  .filter(m -> name.equals(m.getType()))
                                                                  .allMatch(metric -> Double.parseDouble(
                                                                          metric.getValue()) > 0));
                });
    }

    @Test
    public void securedPrometheusTest() throws Exception {
        setPrometheusSecurity(true);
        makeRequests();

        List<PrometheusMetric> metrics = fetchPrometheusMetrics(false);
        Assertions.assertTrue(metrics.stream().noneMatch(m -> m.getKey().equals("demo_counter_total")),
                "Metrics should not be exposed without authentication");

        metrics = fetchPrometheusMetrics(true);
        Assertions.assertTrue(metrics.stream().anyMatch(m -> m.getKey().equals("demo_counter_total")),
                "'demo_counter_total' is expected");

        setPrometheusSecurity(false);
        makeRequests();
        metrics = fetchPrometheusMetrics(false);
        Assertions.assertTrue(metrics.stream().anyMatch(m -> m.getKey().equals("demo_counter_total")),
                "'demo_counter_total' is expected");
    }

    private void setPrometheusSecurity(boolean enabled) throws Exception {
        executeOperation(Operations.createWriteAttributeOperation(PROMETHEUS_REGISTRY_ADDRESS, "security-enabled", enabled));
        ServerReload.reloadIfRequired(managementClient);
    }
}
