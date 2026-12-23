/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.as.test.clustering.single.ejb.stateful;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import org.assertj.core.api.Assertions;
import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.junit5.ArquillianExtension;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.test.clustering.ejb.EJBDirectory;
import org.jboss.as.test.clustering.ejb.RemoteEJBDirectory;
import org.jboss.as.test.clustering.single.ejb.stateful.bean.Incrementor;
import org.jboss.as.test.clustering.single.ejb.stateful.bean.Result;
import org.jboss.as.test.clustering.single.ejb.stateful.bean.StatefulTimeoutIncrementorBean;
import org.jboss.as.test.shared.ManagementServerSetupTask;
import org.jboss.shrinkwrap.api.Archive;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import jakarta.ejb.NoSuchEJBException;

/**
 * Validates stateful timeout logic for a distributable SFSB.
 * @author Paul Ferraro
 */
@ExtendWith(ArquillianExtension.class)
@ServerSetup(LocalStatefulTimeoutTestCase.ServerSetupTask.class)
public class LocalStatefulTimeoutTestCase {

    private static final String MODULE_NAME = LocalStatefulTimeoutTestCase.class.getSimpleName();
    private static final Duration BEAN_TIMEOUT = Duration.ofSeconds(1L);

    @Deployment(testable = false)
    public static Archive<?> deployment() {
        JavaArchive jar = ShrinkWrap.create(JavaArchive.class, MODULE_NAME + ".jar");
        jar.addPackage(Incrementor.class.getPackage());
        return jar;
    }

    @Test
    void test(@ArquillianResource ManagementClient managementClient) throws Exception {
        try (EJBDirectory directory = new RemoteEJBDirectory(MODULE_NAME)) {
            boolean idleTimeoutElapsed = false;
            try (Incrementor bean = directory.lookupStateful(StatefulTimeoutIncrementorBean.class, Incrementor.class)) {
                Instant start = Instant.now();
                Instant stop = start.plus(BEAN_TIMEOUT.multipliedBy(2L));
                Duration interval = BEAN_TIMEOUT.dividedBy(10L);
                int i = 1;
                // Verify that bean remains valid beyond its initial timeout, so long as it continues to be accessed
                while (Instant.now().isBefore(stop)) {
                    Result<Integer> invResult = bean.increment();

                    Assertions.assertThat(invResult.getValue()).isEqualTo(i++);
                    TimeUnit.NANOSECONDS.sleep(interval.toNanos());
                }
                // Verify bean is not longer valid after idle timeout elapses
                TimeUnit.NANOSECONDS.sleep(BEAN_TIMEOUT.toNanos());
                idleTimeoutElapsed = true;
                Assertions.assertThatExceptionOfType(NoSuchEJBException.class).isThrownBy(() -> bean.increment());
            } catch (NoSuchEJBException e) {
                if (!idleTimeoutElapsed) {
                    throw e;
                }
            }
        }
    }

    static class ServerSetupTask extends ManagementServerSetupTask {
        public ServerSetupTask() {
            super(createContainerConfigurationBuilder()
                    .setupScript(createScriptBuilder()
                        .startBatch()
                            .add("/subsystem=ejb3:write-attribute(name=default-sfsb-cache, value=distributable)")
                        .endBatch()
                        .build())
                    .build());
        }
    }
}
