/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.clustering.server.provider;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.UnaryOperator;

import org.infinispan.Cache;
import org.jboss.as.controller.management.Capabilities;
import org.jboss.as.server.suspend.SuspendableActivityRegistrar;
import org.jboss.msc.service.ServiceName;
import org.wildfly.clustering.function.Supplier;
import org.wildfly.clustering.infinispan.service.InfinispanServiceDescriptor;
import org.wildfly.clustering.server.infinispan.CacheContainerGroup;
import org.wildfly.clustering.server.infinispan.provider.CacheContainerServiceProviderRegistrar;
import org.wildfly.clustering.server.infinispan.provider.CacheServiceProviderRegistrar;
import org.wildfly.clustering.server.service.BinaryServiceConfiguration;
import org.wildfly.clustering.server.service.ClusteringServiceDescriptor;
import org.wildfly.service.BlockingLifecycle;
import org.wildfly.subsystem.service.ServiceDependency;
import org.wildfly.subsystem.service.ServiceInstaller;

/**
 * Used to create a configured ServiceInstaller for the distrbuted variant of the ServiceProviderRegistrar clustering abstraction.
 * @author Paul Ferraro
 */
public class CacheServiceProviderRegistrarServiceInstallerFactory<T> extends AbstractServiceProviderRegistrarServiceInstallerFactory<T> {

    @Override
    public ServiceInstaller apply(BinaryServiceConfiguration configuration) {
        ServiceDependency<CacheContainerGroup> group = configuration.getServiceDependency(ClusteringServiceDescriptor.GROUP).map(CacheContainerGroup.class::cast);
        ServiceDependency<Cache<?, ?>> cache = configuration.getServiceDependency(InfinispanServiceDescriptor.CACHE);
        ServiceDependency<SuspendableActivityRegistrar> activityRegistrar = ServiceDependency.on(SuspendableActivityRegistrar.SERVICE_DESCRIPTOR);
        ServiceDependency<Executor> executor = ServiceDependency.on(Capabilities.MANAGEMENT_EXECUTOR);
        ServiceName name = configuration.resolveServiceName(this.getServiceDescriptor());
        CacheServiceProviderRegistrar.Configuration config = new CacheServiceProviderRegistrar.Configuration() {
            @SuppressWarnings("unchecked")
            @Override
            public <K, V> Cache<K, V> getCache() {
                return (Cache<K, V>) cache.get();
            }

            @Override
            public CacheContainerGroup getGroup() {
                return group.get();
            }
        };
        UnaryOperator<CacheContainerServiceProviderRegistrar<T>> decorator = new UnaryOperator<>() {
            @Override
            public CacheContainerServiceProviderRegistrar<T> apply(CacheContainerServiceProviderRegistrar<T> registrar) {
                return new SuspendableCacheContainerServiceProviderRegistrar<>(registrar, activityRegistrar.get(), executor.get());
            }
        };
        return ServiceInstaller.BlockingBuilder.of(Supplier.of(config).<CacheServiceProviderRegistrar<T>>thenApply(CacheServiceProviderRegistrar::new), executor)
                .provides(name)
                .requires(List.of(group, cache, activityRegistrar))
                .withLifecycle(BlockingLifecycle.autoClose())
                .map(decorator)
                .build();
    }
}
