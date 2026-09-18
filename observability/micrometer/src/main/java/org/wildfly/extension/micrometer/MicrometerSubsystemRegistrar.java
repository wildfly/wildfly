/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.extension.micrometer;

import static org.jboss.as.controller.PathAddress.EMPTY_ADDRESS;
import static org.jboss.as.server.deployment.Phase.DEPENDENCIES;
import static org.jboss.as.server.deployment.Phase.DEPENDENCIES_MICROMETER;
import static org.jboss.as.server.deployment.Phase.POST_MODULE;
import static org.jboss.as.server.deployment.Phase.POST_MODULE_MICROMETER;
import static org.wildfly.extension.micrometer.MicrometerExtensionLogger.MICROMETER_LOGGER;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import org.jboss.as.controller.AttributeDefinition;
import org.jboss.as.controller.ModelControllerClientFactory;
import org.jboss.as.controller.OperationContext;
import org.jboss.as.controller.OperationFailedException;
import org.jboss.as.controller.OperationStepHandler;
import org.jboss.as.controller.PathAddress;
import org.jboss.as.controller.PathElement;
import org.jboss.as.controller.ProcessStateNotifier;
import org.jboss.as.controller.ResourceDefinition;
import org.jboss.as.controller.ResourceRegistration;
import org.jboss.as.controller.SimpleAttributeDefinition;
import org.jboss.as.controller.SimpleAttributeDefinitionBuilder;
import org.jboss.as.controller.StringListAttributeDefinition;
import org.jboss.as.controller.SubsystemRegistration;
import org.jboss.as.controller.client.helpers.MeasurementUnit;
import org.jboss.as.controller.descriptions.ModelDescriptionConstants;
import org.jboss.as.controller.descriptions.ParentResourceDescriptionResolver;
import org.jboss.as.controller.descriptions.SubsystemResourceDescriptionResolver;
import org.jboss.as.controller.management.Capabilities;
import org.jboss.as.controller.notification.NotificationHandlerRegistry;
import org.jboss.as.controller.operations.common.Util;
import org.jboss.as.controller.registry.AttributeAccess;
import org.jboss.as.controller.registry.ManagementResourceRegistration;
import org.jboss.as.controller.registry.Resource;
import org.jboss.as.version.Stability;
import org.jboss.dmr.ModelNode;
import org.jboss.dmr.ModelType;
import org.wildfly.extension.micrometer.otlp.OtlpRegistryDefinitionRegistrar;
import org.wildfly.extension.micrometer.prometheus.PrometheusRegistryDefinitionRegistrar;
import org.wildfly.extension.micrometer.registry.WildFlyCompositeRegistry;
import org.wildfly.extension.observability.shared.FilterDefinitionRegistrar;
import org.wildfly.extension.observability.shared.FilterModel;
import org.wildfly.service.BlockingLifecycle;
import org.wildfly.service.Installer.StartWhen;
import org.wildfly.service.descriptor.NullaryServiceDescriptor;
import org.wildfly.subsystem.resource.AttributeTranslation;
import org.wildfly.subsystem.resource.ManagementResourceRegistrar;
import org.wildfly.subsystem.resource.ManagementResourceRegistrationContext;
import org.wildfly.subsystem.resource.ResourceDescriptor;
import org.wildfly.subsystem.resource.SubsystemResourceDefinitionRegistrar;
import org.wildfly.subsystem.resource.operation.ResourceOperationRuntimeHandler;
import org.wildfly.subsystem.service.ResourceServiceConfigurator;
import org.wildfly.subsystem.service.ResourceServiceInstaller;
import org.wildfly.subsystem.service.ServiceDependency;
import org.wildfly.subsystem.service.ServiceInstaller;

public class MicrometerSubsystemRegistrar implements SubsystemResourceDefinitionRegistrar, ResourceServiceConfigurator {
    private static final String MICROMETER_MODULE = "org.wildfly.extension.micrometer";
    private static final String MICROMETER_API_MODULE = "org.wildfly.micrometer.deployment";
    private static final String CAPABILITY_NAME_METRICS = "org.wildfly.extension.metrics.registry";
    private static final String CAPABILITY_NAME_OPENTELEMETRY = "org.wildfly.extension.opentelemetry";

    public static final PathElement SUBSYSTEM_PATH = SubsystemResourceDefinitionRegistrar.pathElement(MicrometerConfigurationConstants.NAME);
    public static final ParentResourceDescriptionResolver RESOLVER =
            new SubsystemResourceDescriptionResolver(MicrometerConfigurationConstants.NAME, MicrometerSubsystemRegistrar.class);
    static final NullaryServiceDescriptor<MicrometerService> MICROMETER_SERVICE = NullaryServiceDescriptor.of(MICROMETER_MODULE + ".service", MicrometerService.class);

    public static final NullaryServiceDescriptor<CompositeMeterRegistry> COMPOSITE_METER_REGISTRY = NullaryServiceDescriptor.of(MICROMETER_MODULE + ".registry", CompositeMeterRegistry.class);
    private static final NullaryServiceDescriptor<WildFlyCompositeRegistry> WILDFLY_METER_REGISTRY = COMPOSITE_METER_REGISTRY.asType(WildFlyCompositeRegistry.class);

    static final String[] EXPORTED_MODULES = {
            MICROMETER_API_MODULE,
            "io.opentelemetry.otlp",
            "io.micrometer"
    };

    public static final SimpleAttributeDefinition ENDPOINT = SimpleAttributeDefinitionBuilder
            .create(MicrometerConfigurationConstants.ENDPOINT, ModelType.STRING)
            .setAttributeGroup(MicrometerConfigurationConstants.OTLP_REGISTRY)
            .setRequired(false)
            .addFlag(AttributeAccess.Flag.ALIAS)
            .setAllowExpression(true)
            .setRestartAllServices()
            .build();

    public static final SimpleAttributeDefinition STEP = SimpleAttributeDefinitionBuilder
            .create(MicrometerConfigurationConstants.STEP, ModelType.LONG, true)
            .setAttributeGroup(MicrometerConfigurationConstants.OTLP_REGISTRY)
            .setDefaultValue(new ModelNode(60L))
            .setMeasurementUnit(MeasurementUnit.SECONDS)
            .addFlag(AttributeAccess.Flag.ALIAS)
            .setAllowExpression(true)
            .setRestartAllServices()
            .build();

    public static final SimpleAttributeDefinition SYSTEM_METRICS = SimpleAttributeDefinitionBuilder
            .create(MicrometerConfigurationConstants.SYSTEM_METRICS, ModelType.BOOLEAN, true)
            .setDefaultValue(ModelNode.TRUE)
            .setAllowExpression(true)
            .setRestartAllServices()
            .setStability(Stability.COMMUNITY)
            .build();

    static final StringListAttributeDefinition EXPOSED_SUBSYSTEMS =
            new StringListAttributeDefinition.Builder("exposed-subsystems")
                    .setDefaultValue(ModelNode.fromJSONString("[\"*\"]"))
                    .setRequired(false)
                    .setRestartAllServices()
                    .build();

    static final Collection<AttributeDefinition> ATTRIBUTES = List.of(EXPOSED_SUBSYSTEMS, SYSTEM_METRICS);

    @Override
    public ManagementResourceRegistration register(SubsystemRegistration parent, ManagementResourceRegistrationContext context) {
        ManagementResourceRegistration registration =
            parent.registerSubsystemModel(ResourceDefinition.builder(ResourceRegistration.of(SUBSYSTEM_PATH), RESOLVER).build());
        UnaryOperator<PathAddress> translator = pathElements -> pathElements.append(OtlpRegistryDefinitionRegistrar.PATH);
        ResourceOperationRuntimeHandler runtimeHandler = ResourceOperationRuntimeHandler.configureService(this);
        ResourceDescriptor descriptor = ResourceDescriptor.builder(RESOLVER)
            .withRuntimeHandler(runtimeHandler)
            .addAttributes(ATTRIBUTES)
            .translateAttribute(ENDPOINT, new OtlpAttributeTranslation(ENDPOINT, translator))
            .translateAttribute(STEP, new OtlpAttributeTranslation(STEP, translator))
            .withOperationTransformation(ModelDescriptionConstants.ADD, new TranslateOtlpHandler())
            .withDeploymentChainContributor(target -> {
                target.addDeploymentProcessor(MicrometerConfigurationConstants.NAME,
                    DEPENDENCIES,
                    DEPENDENCIES_MICROMETER,
                    new MicrometerDependencyProcessor());
                target.addDeploymentProcessor(MicrometerConfigurationConstants.NAME,
                    POST_MODULE,
                    POST_MODULE_MICROMETER,
                    new MicrometerDeploymentProcessor());
            })
            .build();

        ManagementResourceRegistrar.of(descriptor).register(registration);
        new FilterDefinitionRegistrar(runtimeHandler, RESOLVER).register(registration, context);
        new OtlpRegistryDefinitionRegistrar().register(registration, context);
        new PrometheusRegistryDefinitionRegistrar().register(registration, context);

        return registration;
    }

    @Override
    public ResourceServiceInstaller configure(OperationContext context, ModelNode model) throws OperationFailedException {
        List<String> otherMetrics = new ArrayList<>();
        if (context.getCapabilityServiceSupport().hasCapability(CAPABILITY_NAME_METRICS)) {
            otherMetrics.add("WildFly Metrics");
        }
        if (context.getCapabilityServiceSupport().hasCapability(CAPABILITY_NAME_OPENTELEMETRY)) {
            otherMetrics.add("OpenTelemetry Metrics");
        }
        if (!otherMetrics.isEmpty()) {
            if (Boolean.parseBoolean(System.getProperty("wildfly.multiple.metrics.warn", "true"))) {
                MICROMETER_LOGGER.multipleMetricsSystemsEnabled(String.join(",", otherMetrics));
            }
        }

        List<ResourceServiceInstaller> installers = new ArrayList<>(2);

        installers.add(ServiceInstaller.BlockingBuilder.of(WildFlyCompositeRegistry::new)
                .provides(WILDFLY_METER_REGISTRY)
                .withLifecycle(BlockingLifecycle.autoClose())
                .build());

        WildFlyMicrometerConfig.Builder builder = new WildFlyMicrometerConfig.Builder()
                .exposedSubsystems(MicrometerSubsystemRegistrar.EXPOSED_SUBSYSTEMS.unwrap(context, model))
                .exposeSystemMetrics(MicrometerSubsystemRegistrar.SYSTEM_METRICS.resolveModelAttribute(context, model).asBoolean(true));

        Resource resource = context.readResource(PathAddress.EMPTY_ADDRESS);
        Set<Resource.ResourceEntry> filterChildren = resource.getChildren("filter");
        if (!filterChildren.isEmpty()) {
            builder.addFilters(filterChildren.stream()
                    .map(child -> FilterModel.of(child.getModel()))
                    .toList());
        }

        WildFlyMicrometerConfig micrometerConfig = builder
            .build();

        ServiceDependency<WildFlyCompositeRegistry> registry = ServiceDependency.on(WILDFLY_METER_REGISTRY);
        ServiceDependency<ModelControllerClientFactory> mccf = ServiceDependency.on(ModelControllerClientFactory.SERVICE_DESCRIPTOR);
        ServiceDependency<Executor> executor = ServiceDependency.on(Capabilities.MANAGEMENT_EXECUTOR);
        ServiceDependency<ProcessStateNotifier> processStateNotifier = ServiceDependency.on(ProcessStateNotifier.SERVICE_DESCRIPTOR);
        ServiceDependency<NotificationHandlerRegistry> notificationRegistry = ServiceDependency.on(NotificationHandlerRegistry.SERVICE_DESCRIPTOR);

        Supplier<MicrometerService> serviceSupplier = () -> new MicrometerService.Builder()
                .micrometerConfig(micrometerConfig)
                .modelControllerClient(mccf.get().createClient(executor.get()))
                // Background discovery reads only the added resource's model; metric values use the caller client.
                .discoveryClient(mccf.get().createSuperUserClient(executor.get()))
                .processStateNotifier(processStateNotifier.get())
                .micrometerRegistry(registry.get())
                .executor(executor.get())
                .build();

        AtomicReference<MicrometerService> captor = new AtomicReference<>();

        context.addStep((operationContext, modelNode) -> {
            MicrometerService service = captor.get();
            // Given that this step runs in the VERIFY stage, and our service was started eagerly, the
            // service reference _should_ be non-null.
            if (service != null) {
                service.beginMetricCollection(context.readResourceFromRoot(EMPTY_ADDRESS),
                                              context.getRootResourceRegistration());
            }
        }, OperationContext.Stage.VERIFY);

        installers.add(ServiceInstaller.BlockingBuilder.of(serviceSupplier)
            .provides(MICROMETER_SERVICE)
            .requires(List.of(registry, mccf, executor, processStateNotifier))
            .withLifecycle(BlockingLifecycle.compose(MicrometerService::start, MicrometerService::stop))
            .withCaptor(captor::set) // capture the provided value
            .startWhen(StartWhen.INSTALLED)
            .build());

        ServiceDependency<MicrometerService> micrometerService = ServiceDependency.on(MICROMETER_SERVICE);
        installers.add(ServiceInstaller.BlockingBuilder.of(() -> new MicrometerNotificationHandler(notificationRegistry.get(),
                    address -> micrometerService.get().resourceAdded(address),
                    address -> micrometerService.get().resourceRemoved(address)))
                .requires(List.of(notificationRegistry, micrometerService))
                .withLifecycle(BlockingLifecycle.compose(MicrometerNotificationHandler::start, MicrometerNotificationHandler::stop))
                .startWhen(StartWhen.INSTALLED)
                .build());

        return ResourceServiceInstaller.combine(installers);
    }

    private static class TranslateOtlpHandler implements UnaryOperator<OperationStepHandler> {
        @Override
        public OperationStepHandler apply(OperationStepHandler handler) {
            return (context, operation) -> {
                ModelNode endpoint = operation.remove(ENDPOINT.getName());
                ModelNode step = operation.remove(STEP.getName());
                Map<String, ModelNode> parameters = new TreeMap<>();

                if (endpoint != null) {
                    parameters.put(OtlpRegistryDefinitionRegistrar.ENDPOINT.getName(), endpoint);
                }
                if (step != null) {
                    parameters.put(OtlpRegistryDefinitionRegistrar.STEP.getName(), step);
                }

                if (!parameters.isEmpty()) {
                    ModelNode otlpOperation = Util.createAddOperation(
                        context.getCurrentAddress().append(OtlpRegistryDefinitionRegistrar.PATH), parameters);
                    context.addStep(otlpOperation, context.getResourceRegistration().getOperationEntry(
                            PathAddress.pathAddress(OtlpRegistryDefinitionRegistrar.PATH),
                            ModelDescriptionConstants.ADD).getOperationHandler(),
                        OperationContext.Stage.MODEL, true);
                }
                handler.execute(context, operation);
            };
        }
    }

    static class OtlpAttributeTranslation implements AttributeTranslation {
        private final AttributeTranslation translation;

        OtlpAttributeTranslation(AttributeDefinition attribute, UnaryOperator<PathAddress> addressTranslator) {
            this.translation = AttributeTranslation.relocate(attribute, addressTranslator);
        }

        @Override
        public AttributeDefinition getTargetAttribute() {
            return this.translation.getTargetAttribute();
        }

        @Override
        public UnaryOperator<PathAddress> getPathAddressTranslator() {
            return this.translation.getPathAddressTranslator();
        }

        @Override
        public AttributeValueTranslator getReadAttributeOperationTranslator() {
            return this.translation.getReadAttributeOperationTranslator();
        }

        @Override
        public AttributeValueTranslator getWriteAttributeOperationTranslator() {
            AttributeValueTranslator valueTranslator = this.translation.getWriteAttributeOperationTranslator();
            UnaryOperator<PathAddress> addressTranslator = this.translation.getPathAddressTranslator();
            return new AttributeValueTranslator() {
                @Override
                public ModelNode translate(OperationContext context, ModelNode value) throws OperationFailedException {
                    PathAddress destinationAddress = addressTranslator.apply(context.getCurrentAddress());
                    try {
                        // Does destination resource exist?
                        context.readResourceFromRoot(destinationAddress, false);
                    } catch (Resource.NoSuchResourceException e) {
                        context.addStep(Util.createAddOperation(destinationAddress), context.getRootResourceRegistration().getOperationEntry(destinationAddress, ModelDescriptionConstants.ADD).getOperationHandler(), OperationContext.Stage.MODEL, true);
                    }
                    return valueTranslator.translate(context, value);
                }
            };
        }
    }
}
