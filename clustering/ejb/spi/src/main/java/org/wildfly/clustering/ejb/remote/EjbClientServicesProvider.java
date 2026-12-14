/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.clustering.ejb.remote;

import org.jboss.as.network.ClientMapping;
import org.jboss.msc.service.ServiceName;
import org.wildfly.service.descriptor.NullaryServiceDescriptor;
import org.wildfly.subsystem.service.ServiceDependency;
import org.wildfly.subsystem.service.ServiceInstaller;

import java.util.List;

/**
 * interface defining EjbClientServicesProvider instances, used to install configured EJB client services.
 *
 * @author Paul Ferraro
 */
public interface EjbClientServicesProvider {
    NullaryServiceDescriptor<EjbClientServicesProvider> SERVICE_DESCRIPTOR = NullaryServiceDescriptor.of("org.wildfly.clustering.ejb.ejb-client-services-provider", EjbClientServicesProvider.class);

    /**
     * Returns a number of installers of services, one of which provides a registry of client mappings.
     * @param connectorName the name of the associated remoting connector
     * @param clientMappings a client mappings service dependency
     * @return a number of installers of services, one of which provides a registry of client mappings.
     */
    Iterable<ServiceInstaller> getClientMappingsRegistryServiceInstallers(String connectorName, ServiceDependency<List<ClientMapping>> clientMappings);

    /**
     * Returns an installer of a service that provides a registry of EJB module providers.
     * @param name the name of the installed service
     * @return an installer of a service that provides a registry of EJB module providers.
     */
    Iterable<ServiceInstaller> getModuleProviderRegistrarServiceInstallers(ServiceName name);
}
