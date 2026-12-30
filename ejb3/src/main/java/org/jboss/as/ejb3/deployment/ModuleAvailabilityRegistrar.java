/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.jboss.as.ejb3.deployment;

import org.jboss.ejb.client.EJBModuleIdentifier;
import org.wildfly.clustering.server.GroupMember;
import org.wildfly.clustering.server.Registration;
import org.wildfly.clustering.server.provider.ServiceProviderRegistry;

/**
 * A ModuleAvailabilityRegistrar which manages a view of deployed modules across the cluster.
 *
 * This service is used as the basis for generating module availability updates to remote clients.
 *
 * @author Paul Ferraro
 * @author Richard Achmatowicz
 */
public interface ModuleAvailabilityRegistrar extends ServiceProviderRegistry<EJBModuleIdentifier, GroupMember> {

    /*
     * Returns the local provider corresponding to this instance.
     */
    default GroupMember getLocalMember() {
        return this.getGroup().getLocalMember();
    }

    /*
     * Registers a ModuleAvailabilityRegistrarListener to receive callbacks on module availability-related events.
     */
    Registration register(ModuleAvailabilityRegistrarListener listener);
}
