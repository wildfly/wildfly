/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.micrometer;

import static org.wildfly.extension.micrometer.MicrometerExtensionLogger.MICROMETER_LOGGER;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadDeadlockMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.core.instrument.config.MeterFilter;
import org.jboss.as.controller.LocalModelControllerClient;
import org.jboss.as.controller.PathAddress;
import org.jboss.as.controller.ProcessStateNotifier;
import org.jboss.as.controller.client.helpers.Operations;
import org.jboss.as.controller.descriptions.ModelDescriptionConstants;
import org.jboss.as.controller.registry.ImmutableManagementResourceRegistration;
import org.jboss.as.controller.registry.Resource;
import org.jboss.dmr.ModelNode;
import org.wildfly.extension.micrometer.jmx.JmxMicrometerCollector;
import org.wildfly.extension.micrometer.metrics.MetricRegistration;
import org.wildfly.extension.micrometer.metrics.MicrometerCollector;
import org.wildfly.extension.micrometer.registry.WildFlyCompositeRegistry;
import org.wildfly.extension.observability.shared.FilterModel;

public class MicrometerService {
    private final WildFlyMicrometerConfig micrometerConfig;
    private final LocalModelControllerClient modelControllerClient;
    private final LocalModelControllerClient discoveryClient;
    private final ProcessStateNotifier processStateNotifier;
    private final WildFlyCompositeRegistry micrometerRegistry;
    private final ResourceMetricsRetryQueue resourceMetricsRetryQueue;

    private MicrometerCollector micrometerCollector;
    private ImmutableManagementResourceRegistration modelRegistration;
    private MetricRegistration modelMetrics;
    private final Map<PathAddress, RuntimeException> lastFailures = new ConcurrentHashMap<>();

    /**
     * Creates a service with separate clients for metric reads and asynchronous resource discovery.
     *
     * @param micrometerConfig the Micrometer subsystem configuration
     * @param modelControllerClient the client used to read metric values under the caller's identity
     * @param discoveryClient the client used to discover resource structure in the background
     * @param processStateNotifier the server process state notifier
     * @param micrometerRegistry the registry that receives metrics
     * @param executor the management executor used for asynchronous resource discovery
     */
    private MicrometerService(WildFlyMicrometerConfig micrometerConfig,
                              LocalModelControllerClient modelControllerClient,
                              LocalModelControllerClient discoveryClient,
                              ProcessStateNotifier processStateNotifier,
                              WildFlyCompositeRegistry micrometerRegistry,
                              Executor executor) {
        this.micrometerConfig = micrometerConfig;
        this.modelControllerClient = modelControllerClient;
        this.discoveryClient = discoveryClient;
        this.processStateNotifier = processStateNotifier;
        this.micrometerRegistry = micrometerRegistry;
        this.resourceMetricsRetryQueue = new ResourceMetricsRetryQueue(executor, this::collectResourceMetrics,
                this::unableToCollectMetrics);
    }

    /**
     * Initializes the model collector and installs meter filters before metric registration begins.
     */
    public void start() {
        micrometerCollector = new MicrometerCollector(modelControllerClient, processStateNotifier, micrometerRegistry,
            micrometerConfig.getSubsystemFilter());
        registerMeterFilters();
    }

    public WildFlyCompositeRegistry getMicrometerRegistry() {
        return micrometerRegistry;
    }

    public synchronized MetricRegistration collectDeploymentResourceMetrics(final Resource resource,
                                                                            ImmutableManagementResourceRegistration registration,
                                                                            Function<PathAddress, PathAddress> addressResolver) {
        return micrometerCollector.collectResourceMetrics(resource, registration, addressResolver);
    }

    /**
     * Register enabled system and JMX meters, then walk the initial management resource tree.
     *
     * @param resource the root management resource to inspect
     * @param registration the root management resource registration
     * @return the registration that tracks metrics found in the initial resource tree
     */
    public synchronized MetricRegistration beginMetricCollection(Resource resource,
                                                                 ImmutableManagementResourceRegistration registration) {
        if (micrometerConfig.exposeSystemMetrics()) {
            registerSystemMetrics();
            registerJmxMetrics();
        }

        modelRegistration = registration;
        modelMetrics = micrometerCollector.collectResourceMetrics(resource, registration, Function.identity());
        return modelMetrics;
    }

    /**
     * Queues a newly added management resource for asynchronous metric collection.
     *
     * @param address the address of the added resource
     */
    public synchronized void resourceAdded(PathAddress address) {
        if (modelRegistration == null
                || modelMetrics == null
                || !micrometerCollector.isExposingMetrics(address)
                || modelMetrics.hasVisitedResource(address)) {
            return;
        }
        resourceMetricsRetryQueue.add(address);
    }

    /**
     * Removes metrics and pending collection work for a removed management resource.
     *
     * @param address the address of the removed resource
     */
    public synchronized void resourceRemoved(PathAddress address) {
        resourceMetricsRetryQueue.remove(address);
        lastFailures.remove(address);
        if (modelMetrics != null) {
            modelMetrics.unregister(address);
        }
    }

    /**
     * Stops asynchronous collection and unregisters all model metrics.
     */
    public synchronized void stop() {
        resourceMetricsRetryQueue.stop();
        lastFailures.clear();
        if (modelMetrics != null) {
            modelMetrics.unregister();
            modelMetrics = null;
            modelRegistration = null;
        }
        modelControllerClient.close();
        discoveryClient.close();
    }

    /**
     * Attempts one read and registration for a queued resource.
     *
     * @param pendingResource the queued resource generation
     * @param attempt the one-based attempt number
     * @return {@code true} when processing is complete, otherwise retry
     */
    private synchronized boolean collectResourceMetrics(ResourceMetricsRetryQueue.PendingResource pendingResource, int attempt) {
        PathAddress address = pendingResource.address();

        if (modelRegistration == null || modelMetrics == null) {
            return true;
        }
        ModelNode result = null;
        try {
            // Use a non-recursive read to avoid reading child resources; discovery only needs this resource's model.
            result = discoveryClient.execute(Operations.createReadResourceOperation(address.toModelNode(), false));
        } catch (RuntimeException e) {
            if (resourceMetricsRetryQueue.isPending(pendingResource)) {
                lastFailures.put(address, e);
            }
        }
        if (result != null && Operations.isSuccessfulOutcome(result)) {
            Resource resource = Resource.Factory.create();
            resource.writeModel(result.get(ModelDescriptionConstants.RESULT));
            if (System.nanoTime() < pendingResource.deadline()
                    && resourceMetricsRetryQueue.isPending(pendingResource)) {
                micrometerCollector.collectResourceMetrics(resource, modelRegistration, address,
                        Function.identity(), modelMetrics);
                lastFailures.remove(address);
                return true;
            }
            if (resourceMetricsRetryQueue.isPending(pendingResource)) {
                lastFailures.remove(address);
            }
        }
        return false;
    }

    /**
     * Logs the final failure after an address has exhausted its retry deadline.
     *
     * @param address the resource address that could not be read
     * @param attempts the number of attempts made
     */
    private synchronized void unableToCollectMetrics(PathAddress address, int attempts) {
        RuntimeException lastFailure = lastFailures.remove(address);
        MICROMETER_LOGGER.unableToCollectMetrics(address, attempts,
                lastFailure == null ? "" : ": " + lastFailure.getMessage());
    }

    private void registerMeterFilters() {
        List<FilterModel> filters = micrometerConfig.getFilters();
        filters.stream().filter(filter -> filter.outcome() == FilterModel.Outcome.ACCEPT)
                .forEach(filter -> micrometerRegistry.config().meterFilter(toMeterFilter(filter)));
        filters.stream().filter(filter -> filter.outcome() == FilterModel.Outcome.REJECT)
                .forEach(filter -> micrometerRegistry.config().meterFilter(toMeterFilter(filter)));
    }

    private static MeterFilter toMeterFilter(FilterModel filter) {
        Predicate<Meter.Id> predicate = id ->
                filter.matches(id.getName(), meterType(id), id.getTags().stream()
                        .collect(Collectors.toMap(Tag::getKey, Tag::getValue)));
        return switch (filter.outcome()) {
            case ACCEPT -> MeterFilter.accept(predicate);
            case REJECT -> MeterFilter.deny(predicate);
        };
    }

    /**
     * Converts the Micrometer meter type to the generic management-model value.
     *
     * @param id the Micrometer meter identifier
     * @return the generic meter type
     */
    private static String meterType(Meter.Id id) {
        return id.getType().name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private void registerSystemMetrics() {
        new ClassLoaderMetrics().bindTo(micrometerRegistry);
        new JvmMemoryMetrics().bindTo(micrometerRegistry);
        new JvmGcMetrics().bindTo(micrometerRegistry);
        new ProcessorMetrics().bindTo(micrometerRegistry);
        new JvmThreadMetrics().bindTo(micrometerRegistry);
        new JvmThreadDeadlockMetrics().bindTo(micrometerRegistry);
    }

    private void registerJmxMetrics() {
        try {
            new JmxMicrometerCollector(micrometerRegistry).init();
        } catch (IOException e) {
            throw MICROMETER_LOGGER.failedInitializeJMXRegistrar(e);
        }
    }

    public static class Builder {
        private WildFlyMicrometerConfig micrometerConfig;
        private LocalModelControllerClient modelControllerClient;
        private LocalModelControllerClient discoveryClient;
        private ProcessStateNotifier processStateNotifier;
        private WildFlyCompositeRegistry micrometerRegistry;
        private Executor executor;

        public Builder micrometerConfig(WildFlyMicrometerConfig micrometerConfig) {
            this.micrometerConfig = micrometerConfig;
            return this;
        }

        public Builder modelControllerClient(LocalModelControllerClient modelControllerClient) {
            this.modelControllerClient = modelControllerClient;
            return this;
        }

        /**
         * Supplies the client used to discover resources asynchronously with management privileges.
         *
         * @param discoveryClient the client used to read resource structure
         * @return this builder
         */
        public Builder discoveryClient(LocalModelControllerClient discoveryClient) {
            this.discoveryClient = discoveryClient;
            return this;
        }

        public Builder processStateNotifier(ProcessStateNotifier processStateNotifier) {
            this.processStateNotifier = processStateNotifier;
            return this;
        }

        public Builder micrometerRegistry(WildFlyCompositeRegistry micrometerRegistry) {
            this.micrometerRegistry = micrometerRegistry;
            return this;
        }

        /**
         * Supplies the executor used for asynchronous resource metric collection.
         *
         * @param executor the server-managed executor
         * @return this builder
         */
        public Builder executor(Executor executor) {
            this.executor = executor;
            return this;
        }

        /** Builds a service with separate clients for metric reads and resource discovery. */
        public MicrometerService build() {
            assert micrometerRegistry != null &&
                micrometerConfig != null &&
                modelControllerClient != null &&
                discoveryClient != null &&
                processStateNotifier != null &&
                executor != null;

            return new MicrometerService(micrometerConfig, modelControllerClient, discoveryClient,
                    processStateNotifier, micrometerRegistry, executor);
        }
    }
}
