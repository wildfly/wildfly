/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.jboss.as.jaxrs;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import org.jboss.as.controller.AttributeDefinition;
import org.jboss.as.controller.OperationContext;
import org.jboss.as.controller.OperationFailedException;
import org.jboss.dmr.ModelNode;

/**
 * Holds information about attributes in the subsystem.
 *
 * <p>
 * Only the explicitly defined values are written to a deployment as servlet context parameters. The full set is
 * supplied to RESTEasy as the weakest configuration source, so a value from {@code web.xml}, MicroProfile Config, a
 * system property or an environment variable takes precedence over a subsystem default.
 * </p>
 *
 * <p>
 * An instance is populated while the subsystem boots and read concurrently afterward. It is not safe to populate one
 * from more than one thread.
 * </p>
 *
 * @author <a href="mailto:rsigal@redhat.com">Ron Sigal</a>
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
public class AttributeConfiguration {

    private final Map<String, String> definedValues;
    private final Map<String, String> values;

    public AttributeConfiguration() {
        this.definedValues = new HashMap<>();
        this.values = new HashMap<>();
    }

    /**
     * Resolves the attribute and adds it under the RESTEasy property name derived from the attribute name, using
     * {@link ModelNode#asString()} to convert the value.
     *
     * @param attribute the attribute to resolve
     * @param context   the context used to resolve the attribute
     * @param model     the model the attribute is resolved against
     *
     * @throws OperationFailedException if the attribute cannot be resolved
     */
    void addAttributeValue(final AttributeDefinition attribute, final OperationContext context, final ModelNode model) throws OperationFailedException {
        addAttributeValue(attribute, context, model, ModelNode::asString);
    }

    /**
     * Resolves the attribute and adds it under the name provided, using {@link ModelNode#asString()} to convert the
     * value.
     *
     * @param configName the RESTEasy property name to store the value under
     * @param attribute  the attribute to resolve
     * @param context    the context used to resolve the attribute
     * @param model      the model the attribute is resolved against
     *
     * @throws OperationFailedException if the attribute cannot be resolved
     */
    void addAttributeValue(final String configName, final AttributeDefinition attribute, final OperationContext context, final ModelNode model) throws OperationFailedException {
        addAttributeValue(configName, attribute, context, model, ModelNode::asString);
    }

    /**
     * Resolves the attribute and adds it under the RESTEasy property name derived from the attribute name, which is
     * the attribute name with each {@code -} replaced by a {@code .}.
     *
     * @param attribute   the attribute to resolve
     * @param context     the context used to resolve the attribute
     * @param model       the model the attribute is resolved against
     * @param valueMapper converts the resolved value to the string RESTEasy expects
     *
     * @throws OperationFailedException if the attribute cannot be resolved
     */
    void addAttributeValue(final AttributeDefinition attribute, final OperationContext context, final ModelNode model, final Function<ModelNode, String> valueMapper) throws OperationFailedException {
        addAttributeValue(attribute.getName().replace('-', '.'), attribute, context, model, valueMapper);
    }

    /**
     * Resolves the attribute and adds it under the name provided.
     *
     * <p>
     * An attribute that resolves to an undefined value is not added, which is the case for an attribute that is unset
     * and declares no default. An attribute set in the model is added to both the defined values and the full set of
     * values. One resolved from its default is added only to the full set.
     * </p>
     *
     * @param configName  the RESTEasy property name to store the value under
     * @param attribute   the attribute to resolve
     * @param context     the context used to resolve the attribute
     * @param model       the model the attribute is resolved against
     * @param valueMapper converts the resolved value to the string RESTEasy expects, invoked only for a defined value
     *
     * @throws OperationFailedException if the attribute cannot be resolved
     */
    void addAttributeValue(final String configName, final AttributeDefinition attribute, final OperationContext context, final ModelNode model, final Function<ModelNode, String> valueMapper) throws OperationFailedException {
        final ModelNode resolved = attribute.resolveModelAttribute(context, model);
        if (!resolved.isDefined()) {
            return;
        }
        final String value = valueMapper.apply(resolved);
        if (model.hasDefined(attribute.getName())) {
            definedValues.put(configName, value);
        }
        values.put(configName, value);
    }

    /**
     * A copy of all the attribute names, converted to the RESTEasy property name, and values in the subsystem. This
     * includes default and values as well as defined values.
     *
     * @return a copy of all the attributes in the subsystem keyed by the RESTEasy property name and the value from the
     * subsystem
     */
    public Map<String, String> getValues() {
        return Map.copyOf(values);
    }

    /**
     * A copy of the attribute names, converted to the RESTEasy property name, and values explicitly defined in the
     * subsystem. Values resolved from an attribute's default are not included.
     *
     * @return a copy of the defined attributes in the subsystem keyed by the RESTEasy property name, empty if no
     * attribute is defined
     */
    public Map<String, String> getDefinedValues() {
        return Map.copyOf(definedValues);
    }
}
