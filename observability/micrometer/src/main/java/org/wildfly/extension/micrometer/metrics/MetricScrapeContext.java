/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.micrometer.metrics;

import static org.wildfly.extension.micrometer.MicrometerExtensionLogger.MICROMETER_LOGGER;

import java.util.HashSet;
import java.util.Set;

import io.micrometer.core.instrument.Meter;

/**
 * Tracks model-metric read failures during one thread-confined, caller-scoped Prometheus scrape.
 *
 * <p>The context is deliberately limited to pull scrapes. OTLP push runs without a caller identity and uses its
 * existing in-VM SuperUser read behavior instead of filtering values through this context.
 */
public final class MetricScrapeContext implements AutoCloseable {
    private static final ThreadLocal<MetricScrapeContext> CURRENT = new ThreadLocal<>();

    private final Thread owner = Thread.currentThread();
    private final MetricScrapeContext previous;
    private final Set<Meter.Id> deniedMeters = new HashSet<>();
    private volatile boolean closed;

    /** Saves the previous context and activates this one on the current request thread. */
    private MetricScrapeContext() {
        previous = CURRENT.get();
        CURRENT.set(this);
    }

    /**
     * Starts collecting model-metric access failures for the current Prometheus scrape.
     *
     * @return the scrape context that must be closed after serialization
     */
    public static MetricScrapeContext begin() {
        return new MetricScrapeContext();
    }

    /**
     * Marks a meter as unreadable in the active Prometheus scrape, if one exists. Calls made outside a scrape are
     * ignored so OTLP push retains its existing value-export behavior.
     *
     * @param meterId the meter whose read failed
     */
    public static void deny(Meter.Id meterId) {
        MetricScrapeContext context = CURRENT.get();
        if (context != null && meterId != null) {
            context.deniedMeters.add(meterId);
        }
    }

    /**
     * Returns the meters denied during this scrape.
     *
     * @return an immutable snapshot of denied meter identities
     * @throws IllegalStateException if called from a different thread
     */
    public Set<Meter.Id> deniedMeters() {
        return Set.copyOf(deniedMeters);
    }

    /**
     * Restores the prior scrape context when this scrape finishes.
     *
     * @throws IllegalStateException if this context is not the active context
     * @throws IllegalStateException if called from a different thread
     */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        if (CURRENT.get() != this) {
            throw MICROMETER_LOGGER.mustCloseScrapeContextsInReverseOrder();
        }
        closed = true;
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }
}
