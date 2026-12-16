/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.as.ejb3.local;

import org.jboss.as.ejb3.logging.EjbLogger;
import org.jboss.as.ejb3.deployment.ModuleAvailabilityRegistrar;
import org.jboss.as.ejb3.deployment.ModuleAvailabilityRegistrarListener;
import org.jboss.ejb.client.Affinity;
import org.jboss.ejb.client.EJBClientContext;
import org.jboss.ejb.client.EJBModuleIdentifier;
import org.jboss.msc.service.ServiceName;
import org.wildfly.clustering.server.Group;
import org.wildfly.clustering.server.GroupMember;
import org.wildfly.discovery.AttributeValue;
import org.wildfly.discovery.FilterSpec;
import org.wildfly.discovery.ServiceType;
import org.wildfly.discovery.ServiceURL;
import org.wildfly.discovery.spi.DiscoveryProvider;
import org.wildfly.discovery.spi.DiscoveryRequest;
import org.wildfly.discovery.spi.DiscoveryResult;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * A service which provides EJB client discovery information for local deployments.
 */
public class LocalEJBDiscoveryProvider implements DiscoveryProvider, ModuleAvailabilityRegistrarListener, UnaryOperator<ServiceURL> {

    public static final ServiceName SERVICE_NAME = ServiceName.JBOSS.append("ejb", "localDiscovery");

    private final ModuleAvailabilityRegistrar moduleAvailabilityRegistrar;
    private final List<Group<GroupMember>> groups;

    private final Set<EJBModuleIdentifier> localModules = ConcurrentHashMap.newKeySet();
    private final AtomicReference<ServiceURL> cachedServiceURL = new AtomicReference<>();

    public LocalEJBDiscoveryProvider(ModuleAvailabilityRegistrar moduleAvailabilityRegistrar, List<Group<GroupMember>> groups) {
        this.moduleAvailabilityRegistrar = moduleAvailabilityRegistrar;
        this.groups = groups;
    }

    @Override
    public void listenerAdded(ModuleAvailabilityRegistrar registry) {
        GroupMember localMember = this.moduleAvailabilityRegistrar.getLocalMember();
        // send out the initial list of modules; if the server is suspended, this will not include local modules
        for (EJBModuleIdentifier module : registry.getServices()) {
            if (registry.getProviders(module).contains(localMember)) {
                if (this.localModules.add(module)) {
                    // Invalidate serviceURL
                    this.cachedServiceURL.set(null);
                }
            }
        }
        EjbLogger.EJB3_INVOCATION_LOGGER.debugf("Sending initial module availability to local discovery provider");
    }

    /*
     * Add the locally deployed modules to the cache
     */
    @Override
    public void modulesAvailable(Map<EJBModuleIdentifier, Set<GroupMember>> modules) {
        GroupMember localMember = this.moduleAvailabilityRegistrar.getLocalMember();
        for (Map.Entry<EJBModuleIdentifier, Set<GroupMember>> entry : modules.entrySet()) {
            if (entry.getValue().contains(localMember)) {
                if (this.localModules.add(entry.getKey())) {
                    // Invalidate serviceURL
                    this.cachedServiceURL.set(null);
                }
            }
        }
    }

    /*
     * Remove the locally undeployed modules from the cache
     */
    @Override
    public void modulesUnavailable(Map<EJBModuleIdentifier, Set<GroupMember>> modules) {
        GroupMember localMember = this.moduleAvailabilityRegistrar.getLocalMember();
        for (Map.Entry<EJBModuleIdentifier, Set<GroupMember>> entry : modules.entrySet()) {
            if (entry.getValue().contains(localMember)) {
                if (this.localModules.remove(entry.getKey())) {
                    // Invalidate serviceURL
                    this.cachedServiceURL.set(null);
                }
            }
        }
    }

    @Override
    public ServiceURL apply(ServiceURL url) {
        if (url != null) return url;

        GroupMember localMember = this.moduleAvailabilityRegistrar.getLocalMember();
        ServiceURL.Builder builder = new ServiceURL.Builder();
        builder.setUri(Affinity.LOCAL.getUri()).setAbstractType("ejb").setAbstractTypeAuthority("jboss");
        builder.addAttribute(EJBClientContext.FILTER_ATTR_NODE, AttributeValue.fromString(localMember.getName()));

        // in cluster membership only when the client mappings registries are available
        for (Group<GroupMember> group : this.groups) {
            if (!group.isSingleton()) {
                builder.addAttribute(EJBClientContext.FILTER_ATTR_CLUSTER, AttributeValue.fromString(group.getName()));
            }
        }
        for (EJBModuleIdentifier moduleIdentifier : this.localModules) {
            final String appName = moduleIdentifier.getAppName();
            final String moduleName = moduleIdentifier.getModuleName();
            final String distinctName = moduleIdentifier.getDistinctName();
            if (distinctName.isEmpty()) {
                if (appName.isEmpty()) {
                    builder.addAttribute(EJBClientContext.FILTER_ATTR_EJB_MODULE, AttributeValue.fromString(moduleName));
                } else {
                    builder.addAttribute(EJBClientContext.FILTER_ATTR_EJB_MODULE, AttributeValue.fromString(appName + '/' + moduleName));
                }
            } else {
                if (appName.isEmpty()) {
                    builder.addAttribute(EJBClientContext.FILTER_ATTR_EJB_MODULE_DISTINCT, AttributeValue.fromString(moduleName + '/' + distinctName));
                } else {
                    builder.addAttribute(EJBClientContext.FILTER_ATTR_EJB_MODULE_DISTINCT, AttributeValue.fromString(appName + '/' + moduleName + '/' + distinctName));
                }
            }
        }
        return builder.create();
    }

    @Override
    public DiscoveryRequest discover(ServiceType serviceType, FilterSpec filterSpec, DiscoveryResult result) {
        ServiceURL serviceURL = this.cachedServiceURL.updateAndGet(this);
        if (serviceURL.satisfies(filterSpec)) {
            result.addMatch(serviceURL);
        }
        result.complete();
        return DiscoveryRequest.NULL;
    }
}
