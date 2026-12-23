/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.extension.clustering.ejb;

import org.jboss.as.controller.ServiceNameFactory;
import org.jboss.as.network.ClientMapping;
import org.jboss.msc.service.ServiceName;
import org.wildfly.clustering.ejb.remote.EjbClientServicesProvider;
import org.wildfly.clustering.server.local.LocalGroup;
import org.wildfly.clustering.server.local.provider.DefaultLocalServiceProviderRegistrar;
import org.wildfly.clustering.server.local.registry.LocalRegistry;
import org.wildfly.clustering.server.service.ClusteringServiceDescriptor;
import org.wildfly.service.BlockingLifecycle;
import org.wildfly.subsystem.service.ServiceDependency;
import org.wildfly.subsystem.service.ServiceInstaller;

import java.util.List;

/**
 * A local provider of services providing a client-mappings registry.
 * @author Paul Ferraro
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
        return ServiceDependency.on(ClusteringServiceDescriptor.GROUP, LocalGroup.NAME).map(LocalGroup.class::cast);
    }
}
