/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.clustering.ejb;

import java.util.EnumSet;
import java.util.function.Consumer;

import org.jboss.as.controller.ModelVersion;
import org.jboss.as.controller.PathElement;
import org.jboss.as.controller.ResourceRegistration;
import org.jboss.as.controller.transform.description.ResourceTransformationDescriptionBuilder;

/**
 * Transformer for EJB client services provider resources.
 * @author Richard Achmatowicz
 */
public class EjbClientServicesProviderResourceTransformer implements Consumer<ModelVersion> {

    private final ResourceTransformationDescriptionBuilder parent;

    EjbClientServicesProviderResourceTransformer(ResourceTransformationDescriptionBuilder parent) {
        this.parent = parent;
    }

    @Override
    public void accept(ModelVersion version) {
        // register the two resources local and infinispan
        for (ResourceRegistration registration : EnumSet.complementOf(EnumSet.of(EjbClientServicesProviderResourceRegistration.WILDCARD))) {
            this.parent.addChildRedirection(
                    registration.getPathElement(),
                    PathElement.pathElement(EjbClientServicesProviderResourceDefinitionRegistrar.LEGACY_PATH_KEY, registration.getPathElement().getValue())
            );
        }
    }
}
