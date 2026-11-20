/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.extension.clustering.server;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

import org.jboss.as.server.suspend.ServerResumeContext;
import org.jboss.as.server.suspend.ServerSuspendContext;
import org.jboss.as.server.suspend.SuspendPriority;
import org.jboss.as.server.suspend.SuspendableActivity;
import org.jboss.as.server.suspend.SuspendableActivityRegistrar;
import org.jboss.as.server.suspend.SuspendableActivityRegistration;
import org.jboss.as.server.suspend.SuspensionStateProvider;
import org.wildfly.clustering.context.Contextualizer;
import org.wildfly.clustering.context.DefaultContextualizerFactory;
import org.wildfly.clustering.function.Consumer;
import org.wildfly.clustering.function.Supplier;
import org.wildfly.clustering.function.UnaryOperator;
import org.wildfly.clustering.server.Registrar;
import org.wildfly.clustering.server.Registration;

/**
 * A {@link Registrar} that creates suspendable registrations.
 * @author Paul Ferraro
 */
public class SuspendableRegistrar<R extends Registration> implements Registrar<Supplier<R>> {

    private final SuspendableActivityRegistrar registrar;
    private final Executor executor;

    public SuspendableRegistrar(SuspendableActivityRegistrar registrar, Executor executor) {
        this.registrar = registrar;
        this.executor = executor;
    }

    @Override
    public Registration register(Supplier<R> registrationFactory) {
        AtomicReference<R> reference = new AtomicReference<>();
        Contextualizer contextualizer = DefaultContextualizerFactory.INSTANCE.createContextualizer(Thread.currentThread().getContextClassLoader());
        UnaryOperator<R> createIfAbsent = UnaryOperator.when(Objects::isNull, UnaryOperator.of(Consumer.of(), registrationFactory), UnaryOperator.identity());
        Runnable registrationTask = new Runnable() {
            @Override
            public void run() {
                reference.getAndUpdate(createIfAbsent);
            }
        };
        Runnable closeTask = new Runnable() {
            @Override
            public void run() {
                Consumer.close().accept(reference.getAndSet(null));
            }
        };
        Executor executor = this.executor;
        // Register suspendable activity that closes registration on suspend and re-registers service on resume
        SuspendableActivityRegistration activityRegistration = this.registrar.register(new SuspendableActivity() {
            @Override
            public CompletionStage<Void> prepare(ServerSuspendContext context) {
                return CompletableFuture.runAsync(contextualizer.contextualize(closeTask), executor);
            }

            @Override
            public CompletionStage<Void> suspend(ServerSuspendContext context) {
                return SuspendableActivity.COMPLETED;
            }

            @Override
            public CompletionStage<Void> resume(ServerResumeContext context) {
                return CompletableFuture.runAsync(contextualizer.contextualize(registrationTask), executor);
            }
        }, SuspendPriority.FIRST);
        // If server is not running, defer registration until resume
        if (activityRegistration.getState() == SuspensionStateProvider.State.RUNNING) {
            registrationTask.run();
        }
        return new Registration() {
            @Override
            public void close() {
                try {
                    if (activityRegistration.getState() == SuspensionStateProvider.State.RUNNING) {
                        closeTask.run();
                    }
                } finally {
                    activityRegistration.close();
                }
            }
        };
    }
}
