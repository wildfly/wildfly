/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.extension.micrometer.metrics;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import io.micrometer.core.instrument.Meter;
import org.jboss.as.controller.PathAddress;
import org.wildfly.extension.micrometer.registry.WildFlyRegistry;

public class MetricRegistration {

    private final List<Runnable> registrationTasks = new ArrayList<>();
    private final List<RegisteredMetric> metrics = new ArrayList<>();
    private final Set<PathAddress> visitedResources = new HashSet<>();
    private final WildFlyRegistry registry;

    public MetricRegistration(WildFlyRegistry registry) {
        this.registry = registry;
    }

    public void register() {
        // synchronized to avoid registering same thing twice. Shouldn't really be possible; just being cautious
        synchronized (registry) {
            registrationTasks.forEach(Runnable::run);
            registrationTasks.clear();
        }
    }

    public void unregister() {
        unregister(address -> true);
    }

    public void unregister(PathAddress address) {
        unregister(candidate -> isDescendant(address, candidate));
    }

    private void unregister(Predicate<PathAddress> predicate) {
        synchronized (registry) {
            visitedResources.removeIf(predicate);
            for (Iterator<RegisteredMetric> iterator = metrics.iterator(); iterator.hasNext();) {
                RegisteredMetric metric = iterator.next();
                if (predicate.test(metric.metric().getAddress())) {
                    registry.remove(metric.id());
                    iterator.remove();
                }
            }
        }
    }

    /**
     * Records a resource during metric discovery so later add notifications do not revisit it.
     *
     * @param address the resource address
     * @return {@code true} if the resource has not been visited before
     */
    boolean visitResource(PathAddress address) {
        synchronized (registry) {
            return visitedResources.add(address);
        }
    }

    /**
     * Checks whether metric discovery already visited a resource, including resources without metrics.
     *
     * @param address the resource address
     * @return {@code true} if the resource was visited
     */
    public boolean hasVisitedResource(PathAddress address) {
        synchronized (registry) {
            return visitedResources.contains(address);
        }
    }

    public void registerMetric(WildFlyMetric metric, WildFlyMetricMetadata metadata) {
        metrics.add(new RegisteredMetric(metric, registry.addMeter(metric, metadata)));
    }

    public void addRegistrationTask(Runnable task) {
        synchronized (registry) {
            registrationTasks.add(task);
        }
    }

    private static boolean isDescendant(PathAddress parent, PathAddress candidate) {
        if (candidate.size() < parent.size()) {
            return false;
        }
        return parent.equals(candidate.subAddress(0, parent.size()));
    }

    private record RegisteredMetric(WildFlyMetric metric, Meter.Id id) { }
}
