/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.extension.micrometer;

import java.util.EnumSet;
import javax.xml.stream.XMLStreamException;

import org.jboss.as.subsystem.test.AbstractSubsystemSchemaTest;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

/**
 * Verifies parsing against each Micrometer subsystem namespace.
 *
 * @author <a href="jasondlee@redhat.com">Jason Lee</a>
 */
@RunWith(Parameterized.class)
public class SubsystemParsingTestCase extends AbstractSubsystemSchemaTest<MicrometerSubsystemSchema> {
    private final MicrometerSubsystemSchema schema;

    @Parameters
    public static Iterable<MicrometerSubsystemSchema> parameters() {
        return EnumSet.allOf(MicrometerSubsystemSchema.class);
    }

    /**
     * Creates the parser test for the given namespace.
     *
     * @param schema the namespace whose XML representation is under test
     */
    public SubsystemParsingTestCase(MicrometerSubsystemSchema schema) {
        super(MicrometerConfigurationConstants.NAME, new MicrometerExtension(), schema, MicrometerSubsystemSchema.CURRENT);
        this.schema = schema;
    }

    /**
     * Ensures Prometheus XML is accepted only by the community schema that introduced it.
     *
     * @throws XMLStreamException if parsing community XML fails
     */
    @Test
    public void testPrometheusRegistryNamespace() throws XMLStreamException {
        String xml = String.format("<subsystem xmlns=\"%s\"><otlp-registry/><prometheus-registry/></subsystem>",
                this.schema.getNamespace().getUri());
        if (this.schema.since(MicrometerSubsystemSchema.VERSION_2_0_COMMUNITY)) {
            Assert.assertEquals(3, this.parse(xml).size());
        } else {
            XMLStreamException exception = Assert.assertThrows(XMLStreamException.class, () -> this.parse(xml));
            Assert.assertTrue(exception.getMessage(), exception.getMessage().contains("prometheus-registry"));
        }
    }
}
