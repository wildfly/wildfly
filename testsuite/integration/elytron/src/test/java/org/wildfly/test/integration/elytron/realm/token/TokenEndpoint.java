/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.jboss.as.network.NetworkUtils;

/**
 * A local HTTP endpoint with optional TLS, explicit per-path responses and independent connection/request observations.
 * Responses persist until changed, allowing failure and recovery at the identical URL. No response is implicit after reset.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
final class TokenEndpoint implements AutoCloseable {

    record Request(String method, String path, String authorization, String contentType, String body) {
    }

    private record Response(int status, String body, Duration delay) {
    }

    private final Map<String, Response> responses = new ConcurrentHashMap<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final List<String> unconfiguredRequests = new CopyOnWriteArrayList<>();
    private final AtomicInteger tlsAttempts = new AtomicInteger();
    private MockWebServer server;
    private String origin;

    void start(String host, SSLContext tls) throws IOException {
        server = new MockWebServer();
        server.setProtocolNegotiationEnabled(false);
        if (tls != null) {
            server.useHttps(new ObservingSocketFactory(tls.getSocketFactory()), false);
        }
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                requests.add(new Request(request.getMethod(), request.getPath(), request.getHeader("Authorization"),
                        request.getHeader("Content-Type"), request.getBody().readUtf8()));
                Response response = responses.get(request.getPath());
                if (response == null) {
                    unconfiguredRequests.add(request.getPath());
                    return new MockResponse().setResponseCode(500).setBody("Unconfigured token endpoint: " + request.getPath())
                            .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END);
                }
                // A connection established under ANY must not hide a subsequent DEFAULT hostname check.
                return new MockResponse().setResponseCode(response.status()).setHeader("Content-Type", "application/json")
                        .setBody(response.body()).setHeadersDelay(response.delay().toMillis(), TimeUnit.MILLISECONDS)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END);
            }
        });
        server.start(InetAddress.getByName(host), 0);
        origin = (tls == null ? "http" : "https") + "://" + NetworkUtils.formatPossibleIpv6Address(host) + ":" + server.getPort();
    }

    String url(String path) {
        return origin + path;
    }

    void respond(String path, int status, String body) {
        respond(path, status, body, Duration.ZERO);
    }

    void respond(String path, int status, String body, Duration delay) {
        responses.put(path, new Response(status, body, delay));
    }

    List<Request> recordedRequests() {
        return List.copyOf(requests);
    }

    int requestCount() {
        return requests.size();
    }

    int requestCount(String path) {
        return (int) requests.stream().filter(request -> path.equals(request.path())).count();
    }

    int tlsAttemptCount() {
        return tlsAttempts.get();
    }

    void assertConfigured() {
        assertTrue("Requests reached unconfigured token endpoints: " + unconfiguredRequests, unconfiguredRequests.isEmpty());
    }

    void reset() {
        responses.clear();
        requests.clear();
        unconfiguredRequests.clear();
        tlsAttempts.set(0);
    }

    // Retain the origin and observations so stopped-listener tests can check the same configured URL.
    void stopListener() throws IOException {
        if (server != null) {
            server.shutdown();
            server = null;
        }
    }

    @Override
    public void close() throws IOException {
        try {
            stopListener();
        } finally {
            reset();
            origin = null;
        }
    }

    /** Counts TLS socket creation before the handshake, including attempts rejected before an HTTP request can arrive. */
    private final class ObservingSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;

        private ObservingSocketFactory(SSLSocketFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
            tlsAttempts.incrementAndGet();
            return delegate.createSocket(socket, host, port, autoClose);
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return delegate.createSocket(host, port);
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
            return delegate.createSocket(host, port, local, localPort);
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return delegate.createSocket(host, port);
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
            return delegate.createSocket(host, port, local, localPort);
        }
    }
}
