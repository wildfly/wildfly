/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.jboss.as.ejb3.deployment;

import org.jboss.ejb.client.EJBModuleIdentifier;
import org.wildfly.clustering.server.GroupMember;

import java.util.Map;
import java.util.Set;

/**
 * Listener class that notifies on cluster-wide module availability changes.
 *
 * @author Richard Achmatowicz
 */
public interface ModuleAvailabilityRegistrarListener {

    /*
     * Called when a new listener is added.
     */
    void listenerAdded(final ModuleAvailabilityRegistrar registrar) ;

    /*
     * Provides a map of available modules, and the nodes they reside on, which are deployed on servers in a cluster.
     */
    void modulesAvailable(final Map<EJBModuleIdentifier, Set<GroupMember>> modules) ;

    /*
     * Provides a map of unavailable modules, and the nodes they are no longer reside on,which have been undeployed on
     * servers in a cluster.
     */
    void modulesUnavailable(final Map<EJBModuleIdentifier, Set<GroupMember>> modules) ;

}

