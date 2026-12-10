/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import javax.net.ssl.SSLContext;

import org.jboss.as.arquillian.api.ServerSetupTask;
import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.test.integration.security.common.CoreUtils;

/**
 * Owns endpoint resources in creation order and releases all of them in reverse order, including partial setup failures.
 * Subclasses select their endpoints and optional TLS material without inheriting tests or changing suite stability.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
abstract class TokenEndpointSetupTask implements ServerSetupTask {
    private final List<AutoCloseable> resources = new ArrayList<>();

    @Override
    public final void setup(ManagementClient managementClient, String containerId) throws Exception {
        try {
            // Use the same numeric host for binding, URLs and matching IP SANs, even when node0 is a DNS name.
            String host = InetAddress.getByName(CoreUtils.stripSquareBrackets(managementClient.getMgmtAddress())).getHostAddress();
            startEndpoints(host);
        } catch (Exception | Error failure) {
            try {
                cleanup();
            } catch (Exception cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    protected abstract void startEndpoints(String host) throws Exception;

    final void own(AutoCloseable resource) {
        resources.add(resource);
    }

    protected final void start(TokenEndpoint endpoint, String host, SSLContext tls) throws Exception {
        resources.add(endpoint);
        endpoint.start(host, tls);
    }

    protected final Path directory(String prefix) throws Exception {
        Path directory = Files.createTempDirectory(Path.of("target"), prefix).toAbsolutePath();
        resources.add(() -> {
            try (var paths = Files.walk(directory)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        });
        return directory;
    }

    @Override
    public final void tearDown(ManagementClient managementClient, String containerId) throws Exception {
        cleanup();
    }

    private void cleanup() throws Exception {
        Exception failure = null;
        for (int i = resources.size() - 1; i >= 0; i--) {
            try {
                resources.get(i).close();
            } catch (Exception e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        resources.clear();
        if (failure != null) {
            throw failure;
        }
    }
}
