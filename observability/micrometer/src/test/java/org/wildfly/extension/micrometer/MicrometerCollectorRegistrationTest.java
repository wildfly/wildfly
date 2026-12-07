/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.micrometer;

import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.FAILED;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.FAILURE_DESCRIPTION;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.OUTCOME;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.RESOURCE_ADDED_NOTIFICATION;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.RESOURCE_REMOVED_NOTIFICATION;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.RESULT;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.SUCCESS;
import static org.junit.Assert.assertEquals;

import java.beans.PropertyChangeListener;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;

import io.micrometer.core.instrument.Meter;
import org.jboss.as.controller.ControlledProcessState;
import org.jboss.as.controller.LocalModelControllerClient;
import org.jboss.as.controller.PathAddress;
import org.jboss.as.controller.PathElement;
import org.jboss.as.controller.ProcessStateNotifier;
import org.jboss.as.controller.ProcessType;
import org.jboss.as.controller.SimpleAttributeDefinitionBuilder;
import org.jboss.as.controller.SimpleResourceDefinition;
import org.jboss.as.controller.client.Operation;
import org.jboss.as.controller.client.OperationMessageHandler;
import org.jboss.as.controller.client.OperationResponse;
import org.jboss.as.controller.descriptions.NonResolvingResourceDescriptionResolver;
import org.jboss.as.controller.notification.Notification;
import org.jboss.as.controller.registry.ManagementResourceRegistration;
import org.jboss.as.controller.registry.Resource;
import org.jboss.dmr.ModelNode;
import org.jboss.dmr.ModelType;
import org.junit.Test;
import org.wildfly.extension.micrometer.metrics.MetricMetadata;
import org.wildfly.extension.micrometer.metrics.WildFlyMetric;
import org.wildfly.extension.micrometer.registry.WildFlyCompositeRegistry;

/** Verifies that resource notifications avoid duplicate meters and retry newly added resources. */
public class MicrometerCollectorRegistrationTest {
    private static final PathElement ELEMENT = PathElement.pathElement("subsystem", "test");
    private static final PathAddress ADDRESS = PathAddress.pathAddress(ELEMENT);

    /** A delayed add notification must not queue a resource found in the initial walk, but a re-add must. */
    @Test
    public void ignoresPreviouslyWalkedResourceUntilItIsRemoved() {
        try (TestSetup setup = new TestSetup(true)) {
            assertEquals(setup.initialRegistrations + 1, setup.registry.registrations);

            setup.notifyAdded();
            assertEquals("A late notification must not queue a previously walked resource", 0,
                    setup.submittedTasks.size());
            assertEquals("A late notification must not register the same meter again", setup.initialRegistrations + 1,
                    setup.registry.registrations);

            setup.removeResource();
            setup.addResource();
            assertEquals("A removed and re-added resource must be queued", 1, setup.submittedTasks.size());
            setup.submittedTasks.remove().run();
            assertEquals("A removed and re-added resource must be collected", setup.initialRegistrations + 2,
                    setup.registry.registrations);
        }
    }

    /** A newly added resource must be retried after a transient read failure before its meter is registered. */
    @Test
    public void retriesNewlyAddedResourceAfterFailedRead() {
        try (TestSetup setup = new TestSetup(false)) {
            assertEquals(setup.initialRegistrations, setup.registry.registrations);

            setup.client.failNextRead();
            setup.addResource();
            assertEquals("A new resource must schedule retry work", 1, setup.submittedTasks.size());
            setup.submittedTasks.remove().run();
            assertEquals("A failed resource read must be retried", 2, setup.client.reads);
            assertEquals("The retry must register the new resource meter", setup.initialRegistrations + 1,
                    setup.registry.registrations);
        }
    }

    /** Sets up a model resource, Micrometer service, and deterministic executor for notification tests. */
    private static final class TestSetup implements AutoCloseable {
        private final Resource root = Resource.Factory.create();
        private final CountingRegistry registry = new CountingRegistry();
        private final Queue<Runnable> submittedTasks = new ArrayDeque<>();
        private final TestResourceClient client;
        private final MicrometerService service;
        private final MicrometerNotificationHandler handler;
        private final int initialRegistrations;

        /** Starts the service with or without a child already present for the initial resource walk. */
        private TestSetup(boolean initiallyPresent) {
            if (initiallyPresent) {
                root.registerChild(ELEMENT, Resource.Factory.create());
            }

            ManagementResourceRegistration registration = ManagementResourceRegistration.Factory
                    .forProcessType(ProcessType.EMBEDDED_SERVER)
                    .createRegistration(new SimpleResourceDefinition(null, NonResolvingResourceDescriptionResolver.INSTANCE));
            registration.registerSubModel(new SimpleResourceDefinition(ELEMENT, NonResolvingResourceDescriptionResolver.INSTANCE))
                    .registerMetric(new SimpleAttributeDefinitionBuilder("requests", ModelType.INT).setStorageRuntime().build(),
                            (context, operation) -> context.getResult().set(1));

            ModelNode response = new ModelNode();
            response.get(OUTCOME).set(SUCCESS);
            response.get(RESULT).setEmptyObject();
            client = new TestResourceClient(response);
            service = new MicrometerService.Builder()
                    .micrometerConfig(new WildFlyMicrometerConfig.Builder().exposedSubsystems(List.of("*")).build())
                    .modelControllerClient(client)
                    .discoveryClient(client)
                    .processStateNotifier(new RunningProcessStateNotifier())
                    .micrometerRegistry(registry)
                    .executor(submittedTasks::add)
                    .build();
            service.start();
            initialRegistrations = registry.registrations;
            service.collectRootResourceMetrics(root, registration);
            handler = new MicrometerNotificationHandler(null, service::resourceAdded, service::resourceRemoved);
        }

        /** Delivers an add notification for the test resource. */
        private void notifyAdded() {
            handler.handleNotification(new Notification(RESOURCE_ADDED_NOTIFICATION, ADDRESS, "added"));
        }

        /** Adds the child and emits the notification that schedules resource metric collection. */
        private void addResource() {
            root.registerChild(ELEMENT, Resource.Factory.create());
            notifyAdded();
        }

        /** Removes the child and emits the notification that unregisters its meter. */
        private void removeResource() {
            root.removeChild(ELEMENT);
            handler.handleNotification(new Notification(RESOURCE_REMOVED_NOTIFICATION, ADDRESS, "removed"));
        }

        /** Stops the service and its retry worker after each test. */
        @Override
        public void close() {
            service.stop();
        }
    }

    /** Counts registration attempts while retaining the real Micrometer registry behavior. */
    private static final class CountingRegistry extends WildFlyCompositeRegistry {
        private int registrations;

        /** Counts each attempt to add a meter, including attempts Micrometer coalesces. */
        @Override
        public Meter.Id addMeter(WildFlyMetric metric, MetricMetadata metadata) {
            registrations++;
            return super.addMeter(metric, metadata);
        }
    }

    /** Supplies resource reads, including one requested transient failure, without a management server. */
    private static final class TestResourceClient implements LocalModelControllerClient {
        private final ModelNode response;
        private int reads;
        private boolean failOnNextRead;

        /** Stores the response used for resource discovery and metric reads. */
        private TestResourceClient(ModelNode response) {
            this.response = response;
        }

        /** Makes the next resource discovery read fail so the queue must retry it. */
        private void failNextRead() {
            failOnNextRead = true;
        }

        /** Returns a transient failure once, then successful resource read responses. */
        @Override
        public ModelNode execute(ModelNode operation) {
            reads++;
            if (failOnNextRead) {
                failOnNextRead = false;
                ModelNode failure = new ModelNode();
                failure.get(OUTCOME).set(FAILED);
                failure.get(FAILURE_DESCRIPTION).set("Resource not available yet");
                return failure;
            }
            return response;
        }

        /** Returns the resource read response for operations with attachments. */
        @Override
        public OperationResponse executeOperation(Operation operation, OperationMessageHandler messageHandler) {
            return OperationResponse.Factory.createSimple(response);
        }

        /** Completes asynchronous model operations with the resource read response. */
        @Override
        public CompletableFuture<ModelNode> executeAsync(Operation operation, OperationMessageHandler messageHandler) {
            return CompletableFuture.completedFuture(response);
        }

        /** Completes asynchronous operations with attachments using the resource read response. */
        @Override
        public CompletableFuture<OperationResponse> executeOperationAsync(Operation operation,
                                                                          OperationMessageHandler messageHandler) {
            return CompletableFuture.completedFuture(OperationResponse.Factory.createSimple(response));
        }

        /** Releases no resources because this client only holds an in-memory response. */
        @Override
        public void close() {
        }
    }

    /** Keeps the collector in the state reached after server startup. */
    private static final class RunningProcessStateNotifier implements ProcessStateNotifier {
        /** Returns the running state so the initial registration executes immediately. */
        @Override
        public ControlledProcessState.State getCurrentState() {
            return ControlledProcessState.State.RUNNING;
        }

        /** Accepts the listener without changing state during this test. */
        @Override
        public void addPropertyChangeListener(PropertyChangeListener listener) {
        }

        /** Accepts listener removal without changing state during this test. */
        @Override
        public void removePropertyChangeListener(PropertyChangeListener listener) {
        }
    }
}
