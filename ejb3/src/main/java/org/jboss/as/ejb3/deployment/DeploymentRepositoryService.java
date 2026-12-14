/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.as.ejb3.deployment;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.jboss.as.ejb3.logging.EjbLogger;
import org.jboss.ejb.client.EJBModuleIdentifier;
import org.jboss.msc.service.ServiceName;
import org.wildfly.clustering.function.Consumer;
import org.wildfly.clustering.server.GroupMember;
import org.wildfly.clustering.server.Registration;
import org.wildfly.clustering.server.provider.ServiceProviderRegistrar;
import org.wildfly.clustering.server.provider.ServiceProviderRegistration;
import org.wildfly.clustering.server.provider.ServiceProviderRegistrationEvent;
import org.wildfly.clustering.server.provider.ServiceProviderRegistryListener;
import org.wildfly.service.BlockingLifecycle;

/**
 * Repository for information about deployed modules. This includes information on all the deployed Jakarta Enterprise Beans's in the module
 *
 * @author Stuart Douglas
 * @author Richard Achmatowicz
 */
public class DeploymentRepositoryService implements DeploymentRepository, ModuleAvailabilityRegistrar, BlockingLifecycle {
    public static final ServiceName SERVICE_NAME = ServiceName.JBOSS.append("ee", "deploymentRepository");

    private final ServiceProviderRegistrar<EJBModuleIdentifier, GroupMember> registrar;

    private final AtomicReference<Registration> registration = new AtomicReference<>();
    // concurrent accesses from add/remove and providersChanged(), no need for lock on copy
    private final List<ModuleAvailabilityRegistrarListener> listeners = new CopyOnWriteArrayList<>();

    /**
     * All deployed modules. This is a copy on write map that is updated infrequently and read often.
     */
    private volatile Map<EJBModuleIdentifier, Map.Entry<ModuleDeployment, AtomicReference<ServiceProviderRegistration<EJBModuleIdentifier, GroupMember>>>> modules = Map.of();

    public DeploymentRepositoryService(ServiceProviderRegistrar<EJBModuleIdentifier, GroupMember> registrar) {
        this.registrar = registrar;
    }

    @Override
    public void start()  {
        if (EjbLogger.DEPLOYMENT_LOGGER.isTraceEnabled())
            EjbLogger.DEPLOYMENT_LOGGER.trace("Starting DeploymentRepositoryService");

        // register a global ServiceProviderRegistryListener to receive ServiceProviderRegistry updates
        Consumer.close().accept(this.registration.getAndSet(this.registrar.register(new ModuleAvailabilityRegistrarServiceProviderRegistryListener(this.listeners))));
    }

    @Override
    public void stop() {
        if (EjbLogger.DEPLOYMENT_LOGGER.isTraceEnabled())
            EjbLogger.DEPLOYMENT_LOGGER.trace("Stopping DeploymentRepositoryService");

        // deregister the global ServiceProviderRegistryListener
        Consumer.close().accept(this.registration.getAndSet(null));

        for (Map.Entry<ModuleDeployment, AtomicReference<ServiceProviderRegistration<EJBModuleIdentifier, GroupMember>>> entry : this.modules.values()) {
            Consumer.close().accept(entry.getValue().getAndSet(null));
        }

        this.modules = Map.of();
    }

    // check started status
    @Override
    public boolean isStarted() {
        return this.registration.get() != null;
    }

    // DeploymentRepository interface

    /**
     * Adds a deployment and its metadata to the deployment repository holding information on deployed modules.
     * Information on deployments is held locally and globally:
     * - a server-local map maps moduleId to DeploymentHolder
     * - a cluster-wide service provider registry holds information on which modules are deployed on which servers in the cluster
     *
     * @param moduleId the moduleId of the newly deployed module
     * @param deployment the metadata for the newly deployed module
     */
    @Override
    public void add(EJBModuleIdentifier moduleId, ModuleDeployment deployment) {
        EjbLogger.DEPLOYMENT_LOGGER.tracef("Adding moduleId %s to DeploymentRepository", moduleId);

        synchronized (this) {
            Map<EJBModuleIdentifier, Map.Entry<ModuleDeployment, AtomicReference<ServiceProviderRegistration<EJBModuleIdentifier, GroupMember>>>> modules = new HashMap<>(this.modules);

            // do *not* register modules which are not yet confirmed as started

            // update the local map of deployments
            modules.put(moduleId, Map.entry(deployment, new AtomicReference<>()));
            this.modules = Collections.unmodifiableMap(modules);
        }
    }

    /**
     * Updates the metadata in the deployment repository holding information on deployed modules to reflect the fact that
     * they have started.
     * Information on deployments is held locally and globally:
     * - a server-local map maps moduleId to DeploymentHolder
     * - a cluster-wide service provider registry holds information on which modules are deployed on which servers in the cluster
     *
     * This method will always mark the deployment locally as started.
     * It will only register the module's availability if the local server is not suspended.
     *
     * @param moduleId the moduleId of the newly started module
     * @return true of the deployment has started
     */
    @Override
    public boolean startDeployment(EJBModuleIdentifier moduleId) {
        if (EjbLogger.DEPLOYMENT_LOGGER.isTraceEnabled())
            EjbLogger.DEPLOYMENT_LOGGER.tracef("Starting moduleId %s in DeploymentRepository", moduleId);

        Map.Entry<ModuleDeployment, AtomicReference<ServiceProviderRegistration<EJBModuleIdentifier, GroupMember>>> deployment = this.modules.get(moduleId);
        if (deployment == null) return false;

        if (EjbLogger.DEPLOYMENT_LOGGER.isTraceEnabled())
            EjbLogger.DEPLOYMENT_LOGGER.tracef("Adding registration for moduleId %s to ServiceProviderRegistrar", moduleId);

        // register the moduleId with the ServiceProviderRegistrar
        Consumer.close().accept(deployment.getValue().getAndSet(this.registrar.register(moduleId)));
        return true;
    }

    /**
     * Removes a deployment and its metadata from the deployment repository holding information on deployed modules.
     * Information on deployments is held locally and globally:
     * - a server-local map maps moduleId to DeploymentHolder
     * - a cluster-wide service provider registry holds information on which modules are deployed on which servers in the cluster
     *
     * @param moduleId the moduleId of the newly deployed module
     */
    @Override
    public void remove(EJBModuleIdentifier moduleId) {
        if (EjbLogger.DEPLOYMENT_LOGGER.isTraceEnabled())
            EjbLogger.DEPLOYMENT_LOGGER.tracef("Removing moduleId %s from DeploymentRepository (suspended= %s)", moduleId);

        synchronized (this) {
            Map<EJBModuleIdentifier, Map.Entry<ModuleDeployment, AtomicReference<ServiceProviderRegistration<EJBModuleIdentifier, GroupMember>>>> modules = new HashMap<>(this.modules);

            // remove the DeploymentHolder of the undeployed module from the map
            Map.Entry<ModuleDeployment, AtomicReference<ServiceProviderRegistration<EJBModuleIdentifier, GroupMember>>> deployment = modules.remove(moduleId);
            if (deployment != null) {
                this.modules = Collections.unmodifiableMap(modules);

                // close the registration of the undeployed module in the service provider registry
                // the registration will already be closed if the server is currently suspended
                Consumer.close().accept(deployment.getValue().getAndSet(null));
            }
        }
    }

    // ModuleAvailabilityRegistrar interface

    /**
     * Return the set of modules currently deployed in the cluster.
     *
     * @return a set of EJBModuleIdentifier instances representing each module
     */
    @Override
    public Set<EJBModuleIdentifier> getServices() {
        return this.registrar.getServices();
    }

    /**
     * Return the set providers (nodes) on which this module is deployed.
     * @param service the deployment identifier
     * @return the set of providers
     */
    @Override
    public Set<GroupMember> getProviders(EJBModuleIdentifier service) {
        return this.registrar.getProviders(service);
    }

    /**
     * Return the group member corresponding to this local instance.
     * @return the group member
     */
    @Override
    public GroupMember getLocalMember() {
        return this.registrar.getGroup().getLocalMember();
    }

    // ModuleAvailabilityRegistrarListener interface

    @Override
    public void addListener(final ModuleAvailabilityRegistrarListener listener) {
        this.listeners.add(listener);
        listener.listenerAdded(this);
    }

    @Override
    public void removeListener(final ModuleAvailabilityRegistrarListener listener) {
        this.listeners.remove(listener);
    }

    // DeploymentRepository interface

    @Override
    public Map<EJBModuleIdentifier, ModuleDeployment> getModules() {
        Map<EJBModuleIdentifier, ModuleDeployment> modules = new HashMap<>();
        for (Map.Entry<EJBModuleIdentifier, Map.Entry<ModuleDeployment, AtomicReference<ServiceProviderRegistration<EJBModuleIdentifier, GroupMember>>>> entry : this.modules.entrySet()) {
            modules.put(entry.getKey(), entry.getValue().getKey());
        }
        return modules;
    }

    @Override
    public Map<EJBModuleIdentifier, ModuleDeployment> getStartedModules() {
        Map<EJBModuleIdentifier, ModuleDeployment> modules = new HashMap<>();
        for (Map.Entry<EJBModuleIdentifier, Map.Entry<ModuleDeployment, AtomicReference<ServiceProviderRegistration<EJBModuleIdentifier, GroupMember>>>> entry : this.modules.entrySet()) {
            if (entry.getValue().getValue().get() != null) {
                modules.put(entry.getKey(), entry.getValue().getKey());
            }
        }
        return modules;
    }

    /*
     * This listener is notified of changes for a particular service that has been registered.
     */
    class ModuleAvailabilityRegistrarServiceProviderRegistryListener implements ServiceProviderRegistryListener<EJBModuleIdentifier, GroupMember> {

        private final List<ModuleAvailabilityRegistrarListener> listeners;

        public ModuleAvailabilityRegistrarServiceProviderRegistryListener(List<ModuleAvailabilityRegistrarListener> listeners) {
            this.listeners = listeners;
        }

        /**
         * Use the information on changes in providers to notify listeners that modules have been added or removed.
         * NOTE: called even when the change in providers is locally initiated.
         *
         * @param event a registration event describing members providing the given service
         */
        @Override
        public void providersChanged(EJBModuleIdentifier moduleId, ServiceProviderRegistrationEvent<GroupMember> event) {
            if (EjbLogger.DEPLOYMENT_LOGGER.isTraceEnabled())
                EjbLogger.DEPLOYMENT_LOGGER.tracef("ModuleAvailabilityRegistrarServiceProviderRegistrationListener: Calling providersChanged() for module %s : previous = %s, current = %s", moduleId, event.getPreviousProviders(), event.getCurrentProviders());

            Set<GroupMember> added = event.getNewProviders();
            Set<GroupMember> removed = event.getObsoleteProviders();

            if (EjbLogger.DEPLOYMENT_LOGGER.isTraceEnabled())
                EjbLogger.DEPLOYMENT_LOGGER.tracef("ModuleAvailabilityRegistrarServiceProviderRegistrationListener: Calling providersChanged() for module %s : added = %s, removed = %s", moduleId, added, removed);

            if (!added.isEmpty()) {
                // some providers were added - create the map
                Map<EJBModuleIdentifier, Set<GroupMember>> map = Map.of(moduleId, added);

                if (EjbLogger.DEPLOYMENT_LOGGER.isTraceEnabled())
                    EjbLogger.DEPLOYMENT_LOGGER.tracef("ModuleAvailabilityRegistrarServiceProviderRegistrationListener: Calling modulesAvailable with map = %s", map);

                // call the listeners (CopyOnWrite avoids interference from add/remove)
                for (ModuleAvailabilityRegistrarListener listener : listeners) {
                    listener.modulesAvailable(map);
                }
            }

            if (!removed.isEmpty()) {
                // some providers were removed - create the map
                Map<EJBModuleIdentifier, Set<GroupMember>> map = Map.of(moduleId, removed);

                if (EjbLogger.DEPLOYMENT_LOGGER.isTraceEnabled())
                    EjbLogger.DEPLOYMENT_LOGGER.tracef("ModuleAvailabilityRegistrarServiceProviderRegistrationListener: Calling modulesUnavailable with map = %s", map);

                // call the listeners (CopyOnWrite avoids interference from add/remove)
                for (ModuleAvailabilityRegistrarListener listener : listeners) {
                    listener.modulesUnavailable(map);
                }
            }
        }
    }
}
