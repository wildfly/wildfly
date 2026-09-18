/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.observability.opentelemetry.application;

import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Records a shared metric name and a deployment-specific metric to expose metric leakage between WARs.
 */
@ApplicationScoped
@Path("/")
public class OtelIsolationResource {
    @Inject
    private Meter meter;

    @Inject
    @ConfigProperty(name = "test.service")
    private String service;

    private LongCounter sharedCounter;
    private LongCounter privateCounter;

    /**
     * Creates counters in this deployment's meter provider so both WARs exercise the same metric name.
     */
    @PostConstruct
    public void initializeCounters() {
        sharedCounter = meter.counterBuilder("otel_isolation_shared").build();
        privateCounter = meter.counterBuilder("otel_isolation_" + service).build();
    }

    /**
     * Records one measurement in each counter for this deployment.
     *
     * @return the deployment marker used by the client test
     */
    @GET
    public String ping() {
        sharedCounter.add(1);
        privateCounter.add(1);
        return service;
    }
}
