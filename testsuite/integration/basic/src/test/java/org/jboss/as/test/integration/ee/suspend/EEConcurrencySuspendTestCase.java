/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.jboss.as.test.integration.ee.suspend;

import static org.jboss.as.test.shared.PermissionUtils.createPermissionsXmlAsset;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.SocketPermission;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.io.FilePermission;
import java.util.Objects;
import java.util.PropertyPermission;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.test.integration.common.HttpRequest;
import org.jboss.as.test.shared.ServerOperation;
import org.jboss.as.test.shared.TestSuiteEnvironment;
import org.jboss.as.test.shared.TimeoutUtil;
import org.jboss.logging.Logger;
import org.jboss.remoting3.security.RemotingPermission;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Tests for suspend/resume functionality with EE concurrency
 */
@RunWith(Arquillian.class)
public class EEConcurrencySuspendTestCase {

    protected static final Logger log = Logger.getLogger(EEConcurrencySuspendTestCase.class);
    private static final Duration SUSPEND_STATE_CHANGE_DURATION = TimeoutUtil.adjust(Duration.ofSeconds(10));

    @ArquillianResource
    private ManagementClient managementClient;

    @Deployment
    public static WebArchive deployment() {

        WebArchive war = ShrinkWrap.create(WebArchive.class, "ee-suspend.war");
        war.addPackage(EEConcurrencySuspendTestCase.class.getPackage());
        war.addPackage(HttpRequest.class.getPackage()).addPackage(ServerOperation.class.getPackage());
        war.addClass(TestSuiteEnvironment.class);
        war.addAsResource(new StringAsset("Dependencies: org.jboss.dmr, org.jboss.as.controller, org.jboss.remoting \n"), "META-INF/MANIFEST.MF");
        war.addAsManifestResource(createPermissionsXmlAsset(
                new RuntimePermission("modifyThread"),
                new PropertyPermission("management.address", "read"),
                new PropertyPermission("node0", "read"),
                new PropertyPermission("jboss.http.port", "read"),
                new RemotingPermission("createEndpoint"),
                new RemotingPermission("connect"),
                new FilePermission(System.getProperty("jboss.inst") + "/standalone/tmp/auth/*", "read"),
                new SocketPermission(TestSuiteEnvironment.getServerAddress() + ":" + TestSuiteEnvironment.getHttpPort(), "connect,resolve")),
                "permissions.xml");
        return war;
    }

    @Test
    public void testRequestInShutdown() throws Exception {

        final String address = "http://" + TestSuiteEnvironment.getServerAddress() + ":" + TestSuiteEnvironment.getHttpPort() + "/ee-suspend/ShutdownServlet";
        ExecutorService executorService = Executors.newSingleThreadExecutor();
        boolean suspended = false;
        try {
            Future<Object> result = executorService.submit(new Callable<Object>() {
                @Override
                public Object call() throws Exception {
                    return HttpRequest.get(address, 60, TimeUnit.SECONDS);
                }
            });

            Thread.sleep(1000); //nasty, but we need to make sure the HTTP request has started

            Assert.assertEquals(ShutdownServlet.TEXT, result.get());

            ServerOperation.SUSPEND_NO_WAIT.execute(this.managementClient);

            waitUntilSuspendStateResult("SUSPENDING");

            ShutdownServlet.requestLatch.countDown();

            waitUntilSuspendStateResult("SUSPENDED");

            //server is now suspended,check we get 503 http status code
            final HttpURLConnection conn = (HttpURLConnection) new URL(address).openConnection();
            try {
                conn.setDoInput(true);
                int responseCode = conn.getResponseCode();
                Assert.assertEquals(503, responseCode);
            } finally {
                conn.disconnect();
            }

            suspended = true;
        } finally {
            ShutdownServlet.requestLatch.countDown();
            executorService.shutdown();

            if (suspended){
                //if suspended, test if it is resumed
                ServerOperation.RESUME.execute(this.managementClient);

                Assert.assertEquals("server-state is not <RUNNING> after resume operation. ", "RUNNING", ServerOperation.READ_SUSPEND_STATE.execute(this.managementClient).asStringOrNull());
            }
        }
    }

    private void waitUntilSuspendStateResult(String expectedResult) throws IOException, InterruptedException {
        Instant deadline = Instant.now().plus(SUSPEND_STATE_CHANGE_DURATION);
        String result = null;
        while (!Objects.equals(expectedResult, result) && Instant.now().isBefore(deadline)) {
            result = ServerOperation.READ_SUSPEND_STATE.execute(this.managementClient).asStringOrNull();
            TimeUnit.MILLISECONDS.sleep(100);
        }
        Assert.assertEquals(expectedResult, result);
    }
}
