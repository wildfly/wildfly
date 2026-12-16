/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.undertow;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;

import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import org.junit.Test;

/**
 * Tests the resolution of the host name used for the management console redirect.
 */
public class ConsoleRedirectServiceTestCase {

    private static final int HTTP_PORT = 8080;
    private static final int MANAGEMENT_PORT = 9990;

    private static HttpServerExchange exchange(final String hostHeader, final String destination) throws Exception {
        final HttpServerExchange exchange = new HttpServerExchange(null);
        exchange.setDestinationAddress(new InetSocketAddress(InetAddress.getByName(destination), HTTP_PORT));
        if (hostHeader != null) {
            exchange.getRequestHeaders().put(Headers.HOST, hostHeader);
        }
        return exchange;
    }

    /**
     * The host name is passed to {@link URI}, so it must be usable there. An IPv6 literal must be handed over
     * without the enclosing brackets; {@code URI} adds them back.
     */
    private static String redirectUri(final String hostname) throws Exception {
        return new URI("http", null, hostname, MANAGEMENT_PORT, "/console", null, null).toString();
    }

    @Test
    public void testIPv4HostHeader() throws Exception {
        final InetAddress management = InetAddress.getByName("127.0.0.1");
        final String hostname = ConsoleRedirectService.ConsoleRedirectHandler.getRedirectHostname(management, exchange("127.0.0.1:8080", "127.0.0.1"));
        assertEquals("127.0.0.1", hostname);
        assertEquals("http://127.0.0.1:9990/console", redirectUri(hostname));
    }

    @Test
    public void testHostHeaderWithoutPort() throws Exception {
        final InetAddress management = InetAddress.getByName("127.0.0.1");
        final String hostname = ConsoleRedirectService.ConsoleRedirectHandler.getRedirectHostname(management, exchange("example.com", "127.0.0.1"));
        assertEquals("example.com", hostname);
        assertEquals("http://example.com:9990/console", redirectUri(hostname));
    }

    /**
     * WFLY-22554: an IPv6 literal in the Host header used to be truncated at the first colon, which produced the
     * bogus host name "[" and made the redirect URI unparseable.
     */
    @Test
    public void testIPv6HostHeader() throws Exception {
        final InetAddress management = InetAddress.getByName("::1");
        final String hostname = ConsoleRedirectService.ConsoleRedirectHandler.getRedirectHostname(management, exchange("[::1]:8080", "::1"));
        assertEquals("::1", hostname);
        assertEquals("http://[::1]:9990/console", redirectUri(hostname));
    }

    @Test
    public void testIPv6HostHeaderWithoutPort() throws Exception {
        final InetAddress management = InetAddress.getByName("::1");
        final String hostname = ConsoleRedirectService.ConsoleRedirectHandler.getRedirectHostname(management, exchange("[::1]", "::1"));
        assertEquals("::1", hostname);
        assertEquals("http://[::1]:9990/console", redirectUri(hostname));
    }

    /**
     * A management interface bound to the IPv6 wildcard address accepts the Host header of any request.
     */
    @Test
    public void testIPv6AnyLocalManagementAddress() throws Exception {
        final InetAddress management = InetAddress.getByName("::");
        final String hostname = ConsoleRedirectService.ConsoleRedirectHandler.getRedirectHostname(management, exchange("[fd00::1]:8080", "fd00::1"));
        assertEquals("fd00::1", hostname);
        assertEquals("http://[fd00::1]:9990/console", redirectUri(hostname));
    }

    /**
     * With no Host header the management address is used, provided both ends are loopback.
     */
    @Test
    public void testNoHostHeaderFallsBackToLoopbackManagementAddress() throws Exception {
        final InetAddress management = InetAddress.getByName("::1");
        final String hostname = ConsoleRedirectService.ConsoleRedirectHandler.getRedirectHostname(management, exchange(null, "::1"));
        assertEquals("0:0:0:0:0:0:0:1", hostname);
        assertEquals("http://[0:0:0:0:0:0:0:1]:9990/console", redirectUri(hostname));
    }

    /**
     * Neither the addresses match nor are both loopback, so the management address must not be exposed.
     */
    @Test
    public void testNonMatchingNonLoopbackAddressIsNotExposed() throws Exception {
        final InetAddress management = InetAddress.getByName("10.0.0.1");
        assertNull(ConsoleRedirectService.ConsoleRedirectHandler.getRedirectHostname(management, exchange(null, "10.0.0.2")));
    }
}
