/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.wildfly.extension.elytron.oidc;

import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.FAILURE_DESCRIPTION;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.OUTCOME;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.SUBSYSTEM;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.SUCCESS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.wildfly.extension.elytron.oidc.ElytronOidcSubsystemDefinition.ELYTRON_CAPABILITY_NAME;
import static org.wildfly.extension.elytron.oidc.SecureServerDefinition.SecureServerAddHandler.HTTP_MANAGEMENT_HTTP_EXTENSIBLE_CAPABILITY;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jboss.as.controller.PathAddress;
import org.jboss.as.controller.PathElement;
import org.jboss.as.controller.ProcessType;
import org.jboss.as.controller.RunningMode;
import org.jboss.as.controller.capability.registry.RuntimeCapabilityRegistry;
import org.jboss.as.controller.extension.ExtensionRegistry;
import org.jboss.as.controller.operations.common.Util;
import org.jboss.as.controller.registry.ManagementResourceRegistration;
import org.jboss.as.controller.registry.Resource;
import org.jboss.as.server.mgmt.domain.ExtensibleHttpManagement;
import org.jboss.as.subsystem.test.AbstractSubsystemTest;
import org.jboss.as.subsystem.test.AdditionalInitialization;
import org.jboss.as.subsystem.test.KernelServices;
import org.jboss.dmr.ModelNode;
import org.jboss.msc.Service;
import org.jboss.msc.service.ServiceBuilder;
import org.jboss.msc.service.ServiceName;
import org.jboss.msc.service.ServiceTarget;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import io.undertow.server.handlers.resource.ResourceManager;

/**
 * Tests the handling of a {@code secure-server} resource on a server that is part of a managed domain. Such a server
 * has no HTTP management interface, so the {@code org.wildfly.management.http.extensible} capability the HTTP management
 * context service depends on is never present there. The resource must be reported as unsupported, the service must
 * not be installed, and a configuration that already contains the resource must not stop the server from booting.
 */
public class OidcDomainServerTestCase extends AbstractSubsystemTest {

    private static final String SECURE_SERVER_NAME = "wildfly-console";
    private static final String PROVIDER_NAME = "keycloak";
    private static final String UNSUPPORTED_MESSAGE_ID = "WFLYOIDC0010";

    private static final PathAddress SUBSYSTEM_ADDRESS = PathAddress.pathAddress(
            PathElement.pathElement(SUBSYSTEM, ElytronOidcExtension.SUBSYSTEM_NAME));
    private static final PathAddress SECURE_SERVER_ADDRESS = SUBSYSTEM_ADDRESS.append(
            ElytronOidcDescriptionConstants.SECURE_SERVER, SECURE_SERVER_NAME);
    private static final ServiceName HTTP_MANAGEMENT_CONTEXT_SERVICE_NAME = ServiceName.of(
            ElytronOidcDescriptionConstants.SECURE_SERVER, SECURE_SERVER_NAME).append("http-management-context");

    private final ExtensibleHttpManagement httpManagement = mock(ExtensibleHttpManagement.class);

    public OidcDomainServerTestCase() {
        super(ElytronOidcExtension.SUBSYSTEM_NAME, new ElytronOidcExtension());
    }

    @Before
    @After
    public void clearOidcConfiguration() {
        OidcConfigService.getInstance().clear();
    }

    @Test
    public void testSecureServerInConfigurationDoesNotPreventBoot() throws Exception {
        List<ModelNode> bootOperations = subsystemAndProviderOperations();
        bootOperations.add(secureServerAddOperation());
        bootOperations.add(credentialAddOperation());
        bootOperations.add(redirectRewriteRuleAddOperation());

        KernelServices services = boot(ProcessType.DOMAIN_SERVER, RunningMode.NORMAL, bootOperations);

        assertNull("The HTTP management context service must not be installed on a server in a managed domain",
                services.getContainer().getService(HTTP_MANAGEMENT_CONTEXT_SERVICE_NAME));
        // a runtime failure while booting does not remove the resource, the configuration is kept as it was
        assertTrue(readSecureServer(services).isDefined());
        assertTrue(readSecureServer(services).hasDefined(ElytronOidcDescriptionConstants.CREDENTIAL,
                ElytronOidcDescriptionConstants.SECRET));
        assertTrue(readSecureServer(services).hasDefined(ElytronOidcDescriptionConstants.REDIRECT_REWRITE_RULE, "rule"));

        // the resource left in the model can still be managed
        ModelNode writeAttribute = Util.getWriteAttributeOperation(SECURE_SERVER_ADDRESS,
                ElytronOidcDescriptionConstants.SSL_REQUIRED, "ALL");
        assertSuccess(services.executeOperation(writeAttribute));
        assertEquals("ALL", readSecureServer(services).get(ElytronOidcDescriptionConstants.SSL_REQUIRED).asString());

        assertSuccess(services.executeOperation(Util.createRemoveOperation(SECURE_SERVER_ADDRESS)));
        assertFalse(readSecureServer(services).isDefined());
    }

    @Test
    public void testSecureServerAddAfterBootIsRejected() throws Exception {
        KernelServices services = boot(ProcessType.DOMAIN_SERVER, RunningMode.NORMAL, subsystemAndProviderOperations());

        ModelNode result = services.executeOperation(secureServerAddOperation());

        assertEquals(result.toString(), "failed", result.get(OUTCOME).asString());
        assertTrue(result.toString(), result.get(FAILURE_DESCRIPTION).asString().contains(UNSUPPORTED_MESSAGE_ID));
        assertFalse("The rejected resource must be rolled back", readSecureServer(services).isDefined());
        assertNull(services.getContainer().getService(HTTP_MANAGEMENT_CONTEXT_SERVICE_NAME));

        // the failed add left no runtime state behind, so the name can be reused by a secure-deployment
        ModelNode secureDeploymentAdd = Util.createAddOperation(
                SUBSYSTEM_ADDRESS.append(ElytronOidcDescriptionConstants.SECURE_DEPLOYMENT, SECURE_SERVER_NAME));
        secureDeploymentAdd.get(ElytronOidcDescriptionConstants.PROVIDER).set(PROVIDER_NAME);
        secureDeploymentAdd.get(ElytronOidcDescriptionConstants.CLIENT_ID).set(SECURE_SERVER_NAME);
        assertSuccess(services.executeOperation(secureDeploymentAdd));
        assertNotNull(OidcConfigService.getInstance().getJSON(SECURE_SERVER_NAME));
    }

    @Test
    public void testSecureServerWithoutClientIdOrResourceIsStillRejectedForThatReason() throws Exception {
        KernelServices services = boot(ProcessType.DOMAIN_SERVER, RunningMode.NORMAL, subsystemAndProviderOperations());

        ModelNode secureServerAdd = secureServerAddOperation();
        secureServerAdd.remove(ElytronOidcDescriptionConstants.CLIENT_ID);
        ModelNode result = services.executeOperation(secureServerAdd);

        assertEquals(result.toString(), "failed", result.get(OUTCOME).asString());
        assertTrue(result.toString(), result.get(FAILURE_DESCRIPTION).asString().contains("WFLYOIDC0007"));
    }

    @Test
    public void testSecureServerAddInAdminOnlyDomainServer() throws Exception {
        KernelServices services = boot(ProcessType.DOMAIN_SERVER, RunningMode.ADMIN_ONLY, subsystemAndProviderOperations());

        assertSuccess(services.executeOperation(secureServerAddOperation()));
        assertTrue(readSecureServer(services).isDefined());
        assertNull(services.getContainer().getService(HTTP_MANAGEMENT_CONTEXT_SERVICE_NAME));
    }

    @Test
    public void testSecureServerOnStandaloneServerInstallsHttpManagementContext() throws Exception {
        List<ModelNode> bootOperations = subsystemAndProviderOperations();
        bootOperations.add(secureServerAddOperation());

        KernelServices services = boot(ProcessType.STANDALONE_SERVER, RunningMode.NORMAL, bootOperations);

        assertNotNull("A standalone server must still install the HTTP management context service",
                services.getContainer().getService(HTTP_MANAGEMENT_CONTEXT_SERVICE_NAME));
        verify(httpManagement).addStaticContext(eq("/oidc/" + SECURE_SERVER_NAME + "/"), any(ResourceManager.class));
        assertNotNull(OidcConfigService.getInstance().getJSON(SECURE_SERVER_NAME));
    }

    private KernelServices boot(ProcessType processType, RunningMode runningMode, List<ModelNode> bootOperations) throws Exception {
        KernelServices services = createKernelServicesBuilder(new TestInitialization(processType, runningMode, httpManagement))
                .setBootOperations(bootOperations).build();
        assertTrue(String.valueOf(services.getBootError()), services.isSuccessfulBoot());
        return services;
    }

    private static List<ModelNode> subsystemAndProviderOperations() {
        List<ModelNode> operations = new ArrayList<>();
        operations.add(Util.createAddOperation(SUBSYSTEM_ADDRESS));
        ModelNode providerAdd = Util.createAddOperation(
                SUBSYSTEM_ADDRESS.append(ElytronOidcDescriptionConstants.PROVIDER, PROVIDER_NAME));
        providerAdd.get(ElytronOidcDescriptionConstants.PROVIDER_URL).set("http://localhost:8080/realms/wildfly-infra");
        operations.add(providerAdd);
        return operations;
    }

    private static ModelNode secureServerAddOperation() {
        ModelNode secureServerAdd = Util.createAddOperation(SECURE_SERVER_ADDRESS);
        secureServerAdd.get(ElytronOidcDescriptionConstants.PROVIDER).set(PROVIDER_NAME);
        secureServerAdd.get(ElytronOidcDescriptionConstants.CLIENT_ID).set(SECURE_SERVER_NAME);
        secureServerAdd.get(ElytronOidcDescriptionConstants.PUBLIC_CLIENT).set(true);
        return secureServerAdd;
    }

    private static ModelNode credentialAddOperation() {
        ModelNode credentialAdd = Util.createAddOperation(
                SECURE_SERVER_ADDRESS.append(ElytronOidcDescriptionConstants.CREDENTIAL, ElytronOidcDescriptionConstants.SECRET));
        credentialAdd.get(ElytronOidcDescriptionConstants.SECRET).set("secret");
        return credentialAdd;
    }

    private static ModelNode redirectRewriteRuleAddOperation() {
        ModelNode ruleAdd = Util.createAddOperation(
                SECURE_SERVER_ADDRESS.append(ElytronOidcDescriptionConstants.REDIRECT_REWRITE_RULE, "rule"));
        ruleAdd.get(ElytronOidcDescriptionConstants.REPLACEMENT).set("/");
        return ruleAdd;
    }

    private static ModelNode readSecureServer(KernelServices services) {
        return services.readWholeModel()
                .get(SUBSYSTEM, ElytronOidcExtension.SUBSYSTEM_NAME)
                .get(ElytronOidcDescriptionConstants.SECURE_SERVER, SECURE_SERVER_NAME);
    }

    private static void assertSuccess(ModelNode result) {
        assertEquals(result.toString(), SUCCESS, result.get(OUTCOME).asString());
    }

    private static class TestInitialization extends AdditionalInitialization {

        private final ProcessType processType;
        private final RunningMode runningMode;
        private final ExtensibleHttpManagement httpManagement;

        TestInitialization(ProcessType processType, RunningMode runningMode, ExtensibleHttpManagement httpManagement) {
            this.processType = processType;
            this.runningMode = runningMode;
            this.httpManagement = httpManagement;
        }

        @Override
        protected ProcessType getProcessType() {
            return processType;
        }

        @Override
        protected RunningMode getRunningMode() {
            return runningMode;
        }

        @Override
        protected void initializeExtraSubystemsAndModel(ExtensionRegistry extensionRegistry, Resource rootResource,
                                                        ManagementResourceRegistration rootRegistration, RuntimeCapabilityRegistry capabilityRegistry) {
            super.initializeExtraSubystemsAndModel(extensionRegistry, rootResource, rootRegistration, capabilityRegistry);
            registerCapabilities(capabilityRegistry, ELYTRON_CAPABILITY_NAME);
            if (processType == ProcessType.STANDALONE_SERVER) {
                // only a server with an HTTP management interface provides this capability
                registerServiceCapability(capabilityRegistry, HTTP_MANAGEMENT_HTTP_EXTENSIBLE_CAPABILITY,
                        ExtensibleHttpManagement.class);
            }
        }

        @Override
        protected void addExtraServices(ServiceTarget target) {
            super.addExtraServices(target);
            if (processType == ProcessType.STANDALONE_SERVER) {
                ServiceName name = ServiceName.parse(HTTP_MANAGEMENT_HTTP_EXTENSIBLE_CAPABILITY);
                ServiceBuilder<?> builder = target.addService();
                Consumer<ExtensibleHttpManagement> injector = builder.provides(name);
                builder.setInstance(Service.newInstance(injector, httpManagement)).install();
            }
        }
    }
}
