/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.as.jaxrs;


import static org.jboss.as.weld.Capabilities.WELD_CAPABILITY_NAME;

import java.lang.annotation.Annotation;
import java.util.Iterator;
import java.util.List;
import java.util.function.Function;

import jakarta.enterprise.inject.Stereotype;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.ext.Provider;
import org.jboss.as.controller.AbstractBoottimeAddStepHandler;
import org.jboss.as.controller.OperationContext;
import org.jboss.as.controller.OperationFailedException;
import org.jboss.as.controller.capability.CapabilityServiceSupport;
import org.jboss.as.controller.registry.Resource;
import org.jboss.as.jaxrs.deployment.JaxrsAnnotationProcessor;
import org.jboss.as.jaxrs.deployment.JaxrsCdiIntegrationProcessor;
import org.jboss.as.jaxrs.deployment.JaxrsComponentDeployer;
import org.jboss.as.jaxrs.deployment.JaxrsDependencyProcessor;
import org.jboss.as.jaxrs.deployment.JaxrsIntegrationProcessor;
import org.jboss.as.jaxrs.deployment.JaxrsMethodParameterProcessor;
import org.jboss.as.jaxrs.deployment.JaxrsScanningProcessor;
import org.jboss.as.jaxrs.deployment.JaxrsSpringProcessor;
import org.jboss.as.jaxrs.logging.JaxrsLogger;
import org.jboss.as.server.AbstractDeploymentChainStep;
import org.jboss.as.server.DeploymentProcessorTarget;
import org.jboss.as.server.deployment.Phase;
import org.jboss.as.weld.WeldCapability;
import org.jboss.dmr.ModelNode;
import org.jboss.dmr.Property;
import org.jboss.msc.service.ServiceTarget;
import org.jboss.resteasy.plugins.server.servlet.ResteasyContextParameters;
import org.jboss.resteasy.spi.ResteasyDeployment;

/**
 * The jaxrs subsystem add update handler.
 *
 * @author Stuart Douglas
 * @author <a href="mailto:rsigal@redhat.com">Ron Sigal</a>
 */
class JaxrsSubsystemAdd extends AbstractBoottimeAddStepHandler {

    private static final Function<ModelNode, String> LIST_TO_STRING = (model) -> {
        final StringBuilder result = new StringBuilder();
        final Iterator<ModelNode> iterator = model.asList().iterator();
        while (iterator.hasNext()) {
            result.append(iterator.next().asString());
            if (iterator.hasNext()) {
                result.append(',');
            }
        }
        return result.toString();
    };

    private static final Function<ModelNode, String> MAP_TO_STRING = (model) -> {
        final StringBuilder result = new StringBuilder();
        final Iterator<Property> iterator = model.asPropertyList().iterator();
        while (iterator.hasNext()) {
            final Property property = iterator.next();
            result.append(property.getName()).append(':').append(property.getValue().asString());
            if (iterator.hasNext()) {
                result.append(',');
            }
        }
        return result.toString();
    };

    protected void performBoottime(final OperationContext context, ModelNode operation, Resource resource) throws OperationFailedException {

        final ServiceTarget serviceTarget = context.getCapabilityServiceTarget();
        JaxrsLogger.JAXRS_LOGGER.resteasyVersion(ResteasyDeployment.class.getPackage().getImplementationVersion());

        final AttributeConfiguration contextConfiguration = createServerConfig(operation, context);

        context.addStep(new AbstractDeploymentChainStep() {
            public void execute(DeploymentProcessorTarget processorTarget) {
                processorTarget.addDeploymentProcessor(JaxrsExtension.SUBSYSTEM_NAME, Phase.PARSE, Phase.PARSE_JAXRS_ANNOTATIONS, new JaxrsAnnotationProcessor());
                processorTarget.addDeploymentProcessor(JaxrsExtension.SUBSYSTEM_NAME, Phase.DEPENDENCIES, Phase.DEPENDENCIES_JAXRS_SPRING, new JaxrsSpringProcessor(serviceTarget));
                processorTarget.addDeploymentProcessor(JaxrsExtension.SUBSYSTEM_NAME, Phase.DEPENDENCIES, Phase.DEPENDENCIES_JAXRS, new JaxrsDependencyProcessor());
                processorTarget.addDeploymentProcessor(JaxrsExtension.SUBSYSTEM_NAME, Phase.POST_MODULE, Phase.POST_MODULE_JAXRS_SCANNING, new JaxrsScanningProcessor());
                processorTarget.addDeploymentProcessor(JaxrsExtension.SUBSYSTEM_NAME, Phase.POST_MODULE, Phase.POST_MODULE_JAXRS_COMPONENT, new JaxrsComponentDeployer());

                CapabilityServiceSupport capabilities = context.getCapabilityServiceSupport();
                if (capabilities.hasCapability(WELD_CAPABILITY_NAME)) {
                    processorTarget.addDeploymentProcessor(JaxrsExtension.SUBSYSTEM_NAME, Phase.POST_MODULE, Phase.POST_MODULE_JAXRS_CDI_INTEGRATION, new JaxrsCdiIntegrationProcessor());
                }
                processorTarget.addDeploymentProcessor(JaxrsExtension.SUBSYSTEM_NAME, Phase.POST_MODULE, Phase.POST_MODULE_JAXRS_METHOD_PARAMETER, new JaxrsMethodParameterProcessor());

                processorTarget.addDeploymentProcessor(JaxrsExtension.SUBSYSTEM_NAME, Phase.INSTALL, Phase.INSTALL_JAXRS_DEPLOYMENT, new JaxrsIntegrationProcessor(contextConfiguration));
            }
        }, OperationContext.Stage.RUNTIME);

        // For Jakarta REST 5.0/EE 12, if CDI is available, we must support the annotations below as bean defining
        if (context.getCapabilityServiceSupport().hasCapability(WELD_CAPABILITY_NAME)) {
            final WeldCapability weldCapability = context.getCapabilityRuntimeAPI(WELD_CAPABILITY_NAME, WeldCapability.class);
            // Add bean defining annotations if they're stereotypes. They are for Jakarta REST 5.0 and later
            for (Class<? extends Annotation> annotation : List.of(ApplicationPath.class, Path.class, Provider.class)) {
                if (annotation.isAnnotationPresent(Stereotype.class)) {
                    weldCapability.addBeanDefiningAnnotation(annotation);
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static AttributeConfiguration createServerConfig(ModelNode configuration, OperationContext context) throws OperationFailedException {
        final AttributeConfiguration config = new AttributeConfiguration();
        config.addAttributeValue(JaxrsAttribute.JAXRS_2_0_REQUEST_MATCHING, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_ADD_CHARSET, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_BUFFER_EXCEPTION_ENTITY, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_DISABLE_HTML_SANITIZER, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_DISABLE_PROVIDERS, context, configuration, LIST_TO_STRING);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_DOCUMENT_EXPAND_ENTITY_REFERENCES, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_DOCUMENT_SECURE_DISABLE_DTDS, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_DOCUMENT_SECURE_PROCESSING_FEATURE, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_GZIP_MAX_INPUT, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_JNDI_RESOURCES, context, configuration, LIST_TO_STRING);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_LANGUAGE_MAPPINGS, context, configuration, MAP_TO_STRING);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_MEDIA_TYPE_MAPPINGS, context, configuration, MAP_TO_STRING);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_MEDIA_TYPE_PARAM_MAPPING, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_ORIGINAL_WEBAPPLICATIONEXCEPTION_BEHAVIOR, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_PATCHFILTER_DISABLED, context, configuration);

        config.addAttributeValue(ResteasyContextParameters.RESTEASY_PREFER_JACKSON_OVER_JSONB,
                JaxrsAttribute.RESTEASY_PREFER_JACKSON_OVER_JSONB, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_PROVIDERS, context, configuration, LIST_TO_STRING);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_RFC7232_PRECONDITIONS, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_ROLE_BASED_SECURITY, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_SECURE_RANDOM_MAX_USE, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_USE_BUILTIN_PROVIDERS, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_USE_CONTAINER_FORM_PARAMS, context, configuration);

        config.addAttributeValue(JaxrsAttribute.RESTEASY_WIDER_REQUEST_MATCHING, context, configuration);

        config.addAttributeValue("resteasy.server.tracing.threshold", JaxrsAttribute.TRACING_THRESHOLD, context, configuration);
        config.addAttributeValue("resteasy.server.tracing.type", JaxrsAttribute.TRACING_TYPE, context, configuration);
        return config;
    }
}
