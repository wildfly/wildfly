/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.extension.opentelemetry;

import static org.jboss.as.controller.PersistentResourceXMLDescription.factory;
import static org.wildfly.extension.opentelemetry.OpenTelemetryConfigurationConstants.EXPORTER_JAEGER;
import static org.wildfly.extension.opentelemetry.OpenTelemetryConfigurationConstants.EXPORTER_TYPE;

import org.jboss.as.controller.PersistentResourceXMLDescription;
import org.jboss.as.controller.PersistentSubsystemSchema;
import org.jboss.as.controller.SubsystemSchema;
import org.jboss.as.controller.xml.VersionedNamespace;
import org.jboss.staxmapper.IntVersion;

/**
 * Defines the XML formats for each OpenTelemetry namespace, including the legacy exporter default.
 */
public enum OpenTelemetrySubsystemSchema implements PersistentSubsystemSchema<OpenTelemetrySubsystemSchema> {
    VERSION_1_0(1, 0), // WildFly 25
    VERSION_1_1(1, 1), // WildFly 31
    ;
    public static final OpenTelemetrySubsystemSchema CURRENT = VERSION_1_1;

    private final VersionedNamespace<IntVersion, OpenTelemetrySubsystemSchema> namespace;

    OpenTelemetrySubsystemSchema(int major, int minor) {
        this.namespace = SubsystemSchema.createSubsystemURN(OpenTelemetryConfigurationConstants.SUBSYSTEM_NAME, new IntVersion(major, minor));
    }

    @Override
    public VersionedNamespace<IntVersion, OpenTelemetrySubsystemSchema> getNamespace() {
        return this.namespace;
    }

    /**
     * Builds the XML parser for this namespace, applying the legacy Jaeger default to version 1.0.
     *
     * @return the XML description for this namespace
     */
    @Override
    public PersistentResourceXMLDescription getXMLDescription() {
        PersistentResourceXMLDescription.Builder builder = factory(this)
                .builder(OpenTelemetryConfigurationConstants.SUBSYSTEM_PATH)
                .addAttributes(OpenTelemetrySubsystemRegistrar.ATTRIBUTES.stream());
        if (this == VERSION_1_0) {
            builder.setAdditionalOperationsGenerator((address, addOperation, operations) -> {
                if (!addOperation.hasDefined(EXPORTER_TYPE)) {
                    addOperation.get(EXPORTER_TYPE).set(EXPORTER_JAEGER);
                }
            });
        }
        return builder.build();
    }
}
