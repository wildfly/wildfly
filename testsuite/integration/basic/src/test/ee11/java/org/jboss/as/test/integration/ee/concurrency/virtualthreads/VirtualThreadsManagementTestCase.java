/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.as.test.integration.ee.concurrency.virtualthreads;

import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.ALLOW_RESOURCE_SERVICE_RESTART;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.FAILURE_DESCRIPTION;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.OPERATION_HEADERS;
import static org.jboss.as.controller.descriptions.ModelDescriptionConstants.SUBSYSTEM;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.naming.InitialContext;
import javax.naming.NameNotFoundException;
import jakarta.enterprise.concurrent.ManagedExecutorService;
import jakarta.enterprise.concurrent.ManagedScheduledExecutorService;
import jakarta.enterprise.concurrent.ManagedThreadFactory;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.controller.PathAddress;
import org.jboss.as.controller.PathElement;
import org.jboss.as.controller.operations.common.Util;
import org.jboss.as.ee.subsystem.EESubsystemModel;
import org.jboss.as.ee.subsystem.EeExtension;
import org.jboss.as.ee.subsystem.ManagedScheduledExecutorServiceResourceDefinition;
import org.jboss.as.test.shared.TimeoutUtil;
import org.jboss.dmr.ModelNode;
import org.jboss.shrinkwrap.api.Archive;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Test case for adding and removing EE concurrent resources that uses Virtual Threads.
 * Please note that all tests are skipped if Java Runtime is earlier than 21.
 *
 * @author Eduardo Martins
 */
@RunWith(Arquillian.class)
public class VirtualThreadsManagementTestCase {

    private static final PathAddress EE_SUBSYSTEM_PATH_ADDRESS = PathAddress.pathAddress(PathElement.pathElement(SUBSYSTEM, EeExtension.SUBSYSTEM_NAME));
    private static final String RESOURCE_NAME = VirtualThreadsManagementTestCase.class.getSimpleName();
    private static final long TASK_EXECUTION_TIMEOUT_IN_NANOS = TimeoutUtil.adjust(Duration.ofSeconds(30)).toNanos();

    @ArquillianResource
    private ManagementClient managementClient;

    @Deployment
    public static Archive<?> deploy() {
        return ShrinkWrap.create(JavaArchive.class, VirtualThreadsManagementTestCase.class.getSimpleName() + ".jar")
                .addClasses(VirtualThreadsManagementTestCase.class)
                .addClasses(TimeoutUtil.class)
                .addAsManifestResource(new StringAsset("Dependencies: org.jboss.as.controller, org.jboss.as.ee, org.jboss.remoting\n"), "MANIFEST.MF");
    }

    private static boolean runtimeSupportsVirtualThreads() {
        // Java runtime supports virtual threads since JDK 21
        return Runtime.version().feature() >= 21;
    }

    private static boolean isVirtual(Thread thread) {
        // Uses reflection to check if a thread is virtual, allowing compilation in earlier Java runtimes that
        // don't support virtual threads, but please note that a Java runtime that supports virtual threads
        // (JDK 21 or later) is assumed and required to run the tests. All ReflectiveOperationException, including
        // NoSuchMethodException, are thus unexpected and re-thrown.
        try {
            Method method = Thread.class.getMethod("isVirtual");
            return (boolean) method.invoke(thread);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Tests that managed thread factories without virtual=true create platform threads
     * @throws Exception
     */
    @Test
    public void testManagedThreadFactoryWithPlatformThreads() throws Exception {
        testManagedThreadFactory(false);
    }

    /**
     * Tests that managed thread factories with virtual=true create virtual threads.
     * @throws Exception
     */
    @Test
    public void testManagedThreadFactoryWithVirtualThreads() throws Exception {
        testManagedThreadFactory(true);
    }

    protected void testManagedThreadFactory(final boolean virtual) throws Exception {
        Assume.assumeTrue(runtimeSupportsVirtualThreads());
        final PathAddress pathAddress = EE_SUBSYSTEM_PATH_ADDRESS.append(EESubsystemModel.MANAGED_THREAD_FACTORY, RESOURCE_NAME);
        final String jndiName = "java:jboss/ee/concurrency/threadfactory/" + RESOURCE_NAME;
        addResource(pathAddress, jndiName, virtual);
        try {
            // lookup and assert that creates virtual threads
            final ManagedThreadFactory managedThreadFactory = (ManagedThreadFactory) new InitialContext().lookup(jndiName);
            assertNotNull(managedThreadFactory);
            assertTrue(virtual == isVirtual(managedThreadFactory.newThread(() -> { })));
        } finally {
            removeResource(pathAddress, jndiName);
        }
    }

    /**
     * Tests that managed executor services without virtual=true uses platform threads
     * @throws Exception
     */
    @Test
    public void testManagedExecutorServiceWithPlatformThreads() throws Exception {
        testManagedExecutorService(false);
    }

    /**
     * Tests that managed executor services with virtual=true uses virtual threads.
     * @throws Exception
     */
    @Test
    public void testManagedExecutorServiceWithVirtualThreads() throws Exception {
        testManagedExecutorService(true);
    }

    protected void testManagedExecutorService(final boolean virtual) throws Exception {
        Assume.assumeTrue(runtimeSupportsVirtualThreads());
        final PathAddress pathAddress = EE_SUBSYSTEM_PATH_ADDRESS.append(EESubsystemModel.MANAGED_EXECUTOR_SERVICE, RESOURCE_NAME);
        final String jndiName = "java:jboss/ee/concurrency/executor/" + RESOURCE_NAME;
        addResource(pathAddress, jndiName, virtual);
        try {
            // lookup and assert tasks run in virtual threads
            final ManagedExecutorService executorService = (ManagedExecutorService) new InitialContext().lookup(jndiName);
            assertNotNull(executorService);
            final Future<Boolean> result = executorService.<Boolean>submit(() -> virtual == isVirtual(Thread.currentThread()));
            assertTrue("ManagedExecutorService did not execute the task on a " + (virtual ? "virtual" : "platform") + " thread", result.get(TASK_EXECUTION_TIMEOUT_IN_NANOS, TimeUnit.NANOSECONDS));
        } finally {
            removeResource(pathAddress, jndiName);
        }
    }

    /**
     * Tests that managed scheduled executor services without virtual=true uses platform threads.
     * @throws Exception
     */
    @Test
    public void testManagedScheduledExecutorServiceWithPlatformThreads() throws Exception {
        testManagedScheduledExecutorService(false);
    }

    /**
     * Tests that managed scheduled executor services with virtual=true uses virtual threads.
     * @throws Exception
     */
    @Test
    public void testManagedScheduledExecutorServiceWithVirtualThreads() throws Exception {
        testManagedScheduledExecutorService(true);
    }

    protected void testManagedScheduledExecutorService(final boolean virtual) throws Exception {
        Assume.assumeTrue(runtimeSupportsVirtualThreads());
        final PathAddress pathAddress = EE_SUBSYSTEM_PATH_ADDRESS.append(EESubsystemModel.MANAGED_SCHEDULED_EXECUTOR_SERVICE, RESOURCE_NAME);
        final String jndiName = "java:jboss/ee/concurrency/scheduledexecutor/" + RESOURCE_NAME;
        addResource(pathAddress, jndiName, virtual);
        try {
            // lookup and assert tasks run in virtual threads
            final ManagedScheduledExecutorService executorService = (ManagedScheduledExecutorService) new InitialContext().lookup(jndiName);
            assertNotNull(executorService);
            final ScheduledFuture<Boolean> result = executorService.<Boolean>schedule(() -> virtual == isVirtual(Thread.currentThread()), 0, TimeUnit.MILLISECONDS);
            assertTrue("ManagedScheduledExecutorService did not execute the task on a " + (virtual ? "virtual" : "platform") + " thread", result.get(TASK_EXECUTION_TIMEOUT_IN_NANOS, TimeUnit.NANOSECONDS));
        } finally {
            removeResource(pathAddress, jndiName);
        }
    }

    /**
     * Adds a Jakarta Concurrency resource.
     * @param pathAddress the pathAddress of the resource to add
     * @param jndiName the jndiName of the resource to add
     * @param virtual if the resource should create/use virtual threads
     * @throws Exception
     */
    private void addResource(PathAddress pathAddress, String jndiName, boolean virtual) throws Exception {
        final ModelNode addOperation = Util.createAddOperation(pathAddress);
        addOperation.get(ManagedScheduledExecutorServiceResourceDefinition.JNDI_NAME).set(jndiName);
        if (virtual) {
            addOperation.get(ManagedScheduledExecutorServiceResourceDefinition.VIRTUAL).set(true);
        }
        final ModelNode addResult = managementClient.getControllerClient().execute(addOperation);
        Assert.assertFalse(addResult.get(FAILURE_DESCRIPTION).toString(), addResult.get(FAILURE_DESCRIPTION).isDefined());
    }

    /**
     * Removes a Jakarta Concurrency resource.
     * @param pathAddress the pathAddress of the resource to remove
     * @param jndiName the jndiName of the resource to remove
     * @throws Exception
     */
    private void removeResource(PathAddress pathAddress, String jndiName) throws Exception {
        // remove
        final ModelNode removeOperation = Util.createRemoveOperation(pathAddress);
        removeOperation.get(OPERATION_HEADERS, ALLOW_RESOURCE_SERVICE_RESTART).set(true);
        final ModelNode removeResult = managementClient.getControllerClient().execute(removeOperation);
        Assert.assertFalse(removeResult.get(FAILURE_DESCRIPTION).toString(), removeResult.get(FAILURE_DESCRIPTION)
                .isDefined());
        try {
            new InitialContext().lookup(jndiName);
            Assert.fail();
        } catch (NameNotFoundException e) {
            // expected
        }
    }
}
