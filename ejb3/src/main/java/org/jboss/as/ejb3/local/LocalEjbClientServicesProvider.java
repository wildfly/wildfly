/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.jboss.as.ejb3.local;

import java.util.List;

import org.jboss.as.controller.ServiceNameFactory;
import org.jboss.as.network.ClientMapping;
import org.jboss.as.server.ServerEnvironment;
import org.jboss.msc.service.ServiceName;
import org.wildfly.clustering.ejb.remote.EjbClientServicesProvider;
import org.wildfly.clustering.server.local.LocalGroup;
import org.wildfly.clustering.server.local.provider.DefaultLocalServiceProviderRegistrar;
import org.wildfly.clustering.server.local.registry.LocalRegistry;
import org.wildfly.clustering.server.service.ClusteringServiceDescriptor;
import org.wildfly.service.BlockingLifecycle;
import org.wildfly.subsystem.service.ServiceDependency;
import org.wildfly.subsystem.service.ServiceInstaller;

/**
 * An {@link EjbClientServicesProvider} for use when no clustering provider is available, e.g. an
 * application client container, or a server profile that configures ejb3 without infinispan.
 * <p>
 * The services it installs are backed by the non-clustered ("local") implementations of the
 * clustering server SPI, which describe a singleton group containing only this node.
 *
 * @author Richard Achmatowicz
 */
public enum LocalEjbClientServicesProvider implements EjbClientServicesProvider {
    INSTANCE;

    @Override
    public Iterable<ServiceInstaller> getClientMappingsRegistryServiceInstallers(String connectorName, ServiceDependency<List<ClientMapping>> clientMappings) {
        // Must be provided beneath the ClusteringServiceDescriptor.REGISTRY base name: EJB3RemoteServiceAdd
        // scans the provided names of each returned installer and aliases any descendant of that base name
        // to EJB3RemoteResourceDefinition.CLIENT_MAPPINGS_REGISTRY/<connectorName>.
        return List.of(ServiceInstaller.BlockingBuilder.of(getLocalGroup().combine(clientMappings, LocalRegistry::ofLocalMemberName))
                .provides(ServiceNameFactory.resolveServiceName(ClusteringServiceDescriptor.REGISTRY, LocalGroup.NAME, connectorName))
                .withLifecycle(BlockingLifecycle.autoClose())
                .build());
    }

    @Override
    public ServiceInstaller getModuleProviderRegistrarServiceInstaller(ServiceName name) {
        return ServiceInstaller.BlockingBuilder.of(getLocalGroup().map(DefaultLocalServiceProviderRegistrar::new))
                .provides(name)
                .withLifecycle(BlockingLifecycle.autoClose())
                .build();
    }

    private static ServiceDependency<LocalGroup> getLocalGroup() {
        return ServiceDependency.on(ServerEnvironment.SERVICE_DESCRIPTOR).map(ServerEnvironment::getNodeName).map(LocalGroup::of);
    }
}
