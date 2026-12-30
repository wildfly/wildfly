/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.clustering.web.undertow.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.undertow.UndertowOptions;
import io.undertow.connector.ByteBufferPool;
import io.undertow.server.HttpHandler;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.protocol.http.HttpServerConnection;
import io.undertow.server.session.SessionConfig;
import io.undertow.server.session.SessionListener;
import io.undertow.server.session.SessionListeners;
import io.undertow.util.Protocols;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.wildfly.clustering.function.Supplier;
import org.wildfly.clustering.server.util.Reference;
import org.wildfly.clustering.session.Session;
import org.wildfly.clustering.session.SessionManager;
import org.wildfly.clustering.session.SessionMetaData;
import org.wildfly.clustering.session.SessionStatistics;
import org.xnio.OptionMap;
import org.xnio.StreamConnection;
import org.xnio.channels.Configurable;
import org.xnio.conduits.ConduitStreamSinkChannel;
import org.xnio.conduits.ConduitStreamSourceChannel;
import org.xnio.conduits.StreamSinkConduit;
import org.xnio.conduits.StreamSourceConduit;

public class DistributableSessionManagerTestCase {
    private final String deploymentName = "mydeployment.war";
    private final SessionManager<Map<String, Object>> manager = mock(SessionManager.class);
    private final SessionListener listener = mock(SessionListener.class);
    private final SessionListeners listeners = new SessionListeners();
    private final SessionStatistics stats = mock(SessionStatistics.class);
    private final RecordableSessionManagerStatistics statistics = mock(RecordableSessionManagerStatistics.class);
    private final Supplier<String> identifierFactory = mock(Supplier.class);

    private DistributableSessionManager adapter;

    @Before
    public void init() {
        when(this.manager.getStatistics()).thenReturn(this.stats);
        when(this.manager.getIdentifierFactory()).thenReturn(this.identifierFactory);

        DistributableSessionManagerConfiguration config = mock(DistributableSessionManagerConfiguration.class);

        when(config.getDeploymentName()).thenReturn(this.deploymentName);
        when(config.getSessionListeners()).thenReturn(this.listeners);
        when(config.getSessionManager()).thenReturn(this.manager);
        when(config.getStatistics()).thenReturn(this.statistics);

        this.adapter = new DistributableSessionManager(config);

        verify(this.manager).getIdentifierFactory();

        this.adapter.registerSessionListener(this.listener);
    }

    @Test
    public void getDeploymentName() {
        assertSame(this.deploymentName, this.adapter.getDeploymentName());
    }

    @Test
    public void start() {
        this.adapter.start();

        verify(this.manager).start();
        verify(this.statistics).reset();
    }

    @Test
    public void stop() {
        this.adapter.stop();

        verify(this.manager).stop();
    }

    @Test
    public void createSessionResponseCommitted() {
        // Ugh - all this, just to get HttpServerExchange.isResponseStarted() to return true
        Configurable configurable = mock(Configurable.class);
        StreamSourceConduit sourceConduit = mock(StreamSourceConduit.class);
        ConduitStreamSourceChannel sourceChannel = new ConduitStreamSourceChannel(configurable, sourceConduit);
        StreamSinkConduit sinkConduit = mock(StreamSinkConduit.class);
        ConduitStreamSinkChannel sinkChannel = new ConduitStreamSinkChannel(configurable, sinkConduit);
        StreamConnection stream = mock(StreamConnection.class);
        String id = "foo";
        int expectedTimeout = 10;

        this.adapter.setDefaultSessionTimeout(expectedTimeout);

        when(this.identifierFactory.get()).thenReturn(id);
        when(stream.getSourceChannel()).thenReturn(sourceChannel);
        when(stream.getSinkChannel()).thenReturn(sinkChannel);

        ByteBufferPool bufferPool = mock(ByteBufferPool.class);
        HttpHandler handler = mock(HttpHandler.class);
        HttpServerConnection connection = new HttpServerConnection(stream, bufferPool, handler, OptionMap.create(UndertowOptions.ALWAYS_SET_DATE, false), 0, null);
        HttpServerExchange exchange = new HttpServerExchange(connection);
        exchange.setProtocol(Protocols.HTTP_1_1);
        exchange.getResponseChannel();

        SessionConfig config = mock(SessionConfig.class);

        io.undertow.server.session.Session session = this.adapter.createSession(exchange, config);

        // Verify that a nonce session was created
        verify(this.manager, never()).createSession(id);

        Assert.assertEquals(id, session.getId());
        Assert.assertEquals(expectedTimeout, session.getMaxInactiveInterval());
    }

    @Test
    public void createSession() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        SessionConfig config = mock(SessionConfig.class);
        Session<Map<String, Object>> session = mock(Session.class);
        SessionMetaData metaData = mock(SessionMetaData.class);
        String sessionId = "session";

        when(this.identifierFactory.get()).thenReturn(sessionId);
        when(this.manager.createSession(sessionId)).thenReturn(session);
        when(session.getId()).thenReturn(sessionId);
        when(session.isValid()).thenReturn(true);
        when(session.getMetaData()).thenReturn(metaData);
        when(config.findSessionId(exchange)).thenReturn("unexpected");

        io.undertow.server.session.Session sessionAdapter = this.adapter.createSession(exchange, config);

        assertNotNull(sessionAdapter);

        verify(this.listener).sessionCreated(sessionAdapter, exchange);
        verify(config).setSessionId(exchange, sessionId);
        verify(this.statistics).record(metaData);

        String expected = "expected";
        when(session.getId()).thenReturn(expected);

        String result = sessionAdapter.getId();
        assertSame(expected, result);
    }

    @Test
    public void getSession() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        SessionConfig config = mock(SessionConfig.class);
        Session<Map<String, Object>> session = mock(Session.class);
        SessionMetaData metaData = mock(SessionMetaData.class);
        String sessionId = "session";

        when(config.findSessionId(exchange)).thenReturn(sessionId);
        when(this.manager.findSession(sessionId)).thenReturn(session);
        when(session.getId()).thenReturn(sessionId);
        when(session.isValid()).thenReturn(true);
        when(session.getMetaData()).thenReturn(metaData);
        when(metaData.isExpired()).thenReturn(false);
        when(metaData.getLastAccessTime()).thenReturn(Optional.of(Instant.now()));

        io.undertow.server.session.Session sessionAdapter = this.adapter.getSession(exchange, config);

        assertNotNull(sessionAdapter);

        verifyNoInteractions(this.statistics);
        verifyNoInteractions(this.identifierFactory);

        String expected = "expected";
        when(session.getId()).thenReturn(expected);

        String result = sessionAdapter.getId();
        assertSame(expected, result);
    }

    @Test
    public void getSessionNoSessionId() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        SessionConfig config = mock(SessionConfig.class);

        when(config.findSessionId(exchange)).thenReturn(null);

        io.undertow.server.session.Session sessionAdapter = this.adapter.getSession(exchange, config);

        assertNull(sessionAdapter);
    }

    @Test
    public void getSessionInvalidCharacters() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        SessionConfig config = mock(SessionConfig.class);
        String sessionId = "session+";

        when(config.findSessionId(exchange)).thenReturn(sessionId);

        io.undertow.server.session.Session sessionAdapter = this.adapter.getSession(exchange, config);

        assertNull(sessionAdapter);

        verifyNoMoreInteractions(this.manager);
    }

    @Test
    public void getSessionNotExists() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        SessionConfig config = mock(SessionConfig.class);
        String sessionId = "session";

        when(config.findSessionId(exchange)).thenReturn(sessionId);
        when(this.manager.findSession(sessionId)).thenReturn(null);

        io.undertow.server.session.Session sessionAdapter = this.adapter.getSession(exchange, config);

        assertNull(sessionAdapter);
    }

    @Test
    public void getSessionInvalid() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        SessionConfig config = mock(SessionConfig.class);
        Session<Map<String, Object>> session = mock(Session.class);
        String sessionId = "session";

        when(config.findSessionId(exchange)).thenReturn(sessionId);
        when(this.manager.findSession(sessionId)).thenReturn(session);
        when(session.getId()).thenReturn(sessionId);
        when(session.isValid()).thenReturn(false);

        io.undertow.server.session.Session sessionAdapter = this.adapter.getSession(exchange, config);

        assertNull(sessionAdapter);

        verifyNoInteractions(this.statistics);
        verify(session).close();
    }

    @Test
    public void getSessionInvalidatedByConcurrentRequest() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        SessionConfig config = mock(SessionConfig.class);
        Session<Map<String, Object>> session = mock(Session.class);
        SessionMetaData metaData = mock(SessionMetaData.class);
        String sessionId = "session";

        when(config.findSessionId(exchange)).thenReturn(sessionId);
        when(this.manager.findSession(sessionId)).thenReturn(session, (Session<Map<String, Object>>) null);
        when(session.getId()).thenReturn(sessionId);
        when(session.isValid()).thenReturn(true);
        when(session.getMetaData()).thenReturn(metaData);
        when(session.getContext()).thenReturn(Map.of());
        when(metaData.getLastAccessTime()).thenReturn(Optional.of(Instant.now()));

        io.undertow.server.session.Session sessionAdapter = this.adapter.getSession(exchange, config);

        assertNotNull(sessionAdapter);
        assertSame(sessionAdapter, this.adapter.getSession(exchange, config));

        when(session.isValid()).thenReturn(false);

        // Undertow detects an invalid session this way
        assertTrue(sessionAdapter.isInvalid());
        assertNull(this.adapter.getSession(exchange, config));

        verify(session).close();

        String newSessionId = "new";
        Session<Map<String, Object>> newSession = mock(Session.class);
        when(this.identifierFactory.get()).thenReturn(newSessionId);
        when(this.manager.createSession(newSessionId)).thenReturn(newSession);
        when(newSession.getId()).thenReturn(newSessionId);
        when(newSession.isValid()).thenReturn(true);
        when(newSession.getMetaData()).thenReturn(metaData);

        io.undertow.server.session.Session newSessionAdapter = this.adapter.createSession(exchange, config);

        assertSame(newSessionAdapter, this.adapter.getSession(exchange, config));
    }

    @Test(timeout = 10000)
    public void getSessionFromListenerDuringConcurrentInvalidate() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        HttpServerExchange concurrentExchange = new HttpServerExchange(null);
        SessionConfig config = mock(SessionConfig.class);
        Session<Map<String, Object>> session = mock(Session.class);
        SessionMetaData metaData = mock(SessionMetaData.class);
        String sessionId = "session";

        when(config.findSessionId(any())).thenReturn(sessionId);
        when(this.manager.findSession(sessionId)).thenReturn(session, session, (Session<Map<String, Object>>) null);
        when(session.getId()).thenReturn(sessionId);
        when(session.isValid()).thenReturn(true);
        when(session.getMetaData()).thenReturn(metaData);
        when(session.getAttributes()).thenReturn(Map.of());
        when(session.getContext()).thenReturn(Map.of());
        when(metaData.getLastAccessTime()).thenReturn(Optional.of(Instant.now()));
        when(this.statistics.getInactiveSessionRecorder()).thenReturn(mock(Recordable.class));
        doAnswer(invocation -> doReturn(false).when(session).isValid()).when(session).invalidate();

        io.undertow.server.session.Session sessionAdapter = this.adapter.getSession(exchange, config);
        io.undertow.server.session.Session concurrentSessionAdapter = this.adapter.getSession(concurrentExchange, config);

        doAnswer(invocation -> {
            concurrentSessionAdapter.invalidate(concurrentExchange);
            assertTrue(sessionAdapter.isInvalid());
            assertNull(this.adapter.getSession(exchange, config));
            return null;
        }).when(this.listener).sessionDestroyed(any(), same(exchange), any());

        sessionAdapter.invalidate(exchange);

        verify(session, times(2)).close();
    }

    @Test
    public void activeSessions() {
        when(this.stats.getActiveSessions()).thenReturn(Collections.singleton("expected"));

        int result = this.adapter.getActiveSessions().size();

        assertEquals(1, result);
    }

    @Test
    public void getTransientSessions() {
        Set<String> result = this.adapter.getTransientSessions();

        assertTrue(result.isEmpty());
    }

    @Test
    public void getActiveSessions() {
        String expected = "expected";
        when(this.stats.getActiveSessions()).thenReturn(Collections.singleton(expected));

        Set<String> result = this.adapter.getActiveSessions();

        assertEquals(1, result.size());
        assertSame(expected, result.iterator().next());
    }

    @Test
    public void getAllSessions() {
        String expected = "expected";
        when(this.stats.getSessions()).thenReturn(Collections.singleton(expected));

        Set<String> result = this.adapter.getAllSessions();

        assertEquals(1, result.size());
        assertSame(expected, result.iterator().next());
    }

    @Test
    public void getSessionByIdentifier() {
        Session<Map<String, Object>> session = mock(Session.class);
        String id = "ABC123";

        doReturn(Reference.of(session)).when(this.manager).getSessionReference(id);

        io.undertow.server.session.Session result = this.adapter.getSession(id);

        verify(this.manager).getSessionReference(id);
        verifyNoMoreInteractions(this.manager);

        Assert.assertNotNull(result);
        Assert.assertSame(id, result.getId());
        Assert.assertSame(this.adapter, result.getSessionManager());
    }

    @Test
    public void getStatistics() {
        assertSame(this.statistics, this.adapter.getStatistics());
    }
}
