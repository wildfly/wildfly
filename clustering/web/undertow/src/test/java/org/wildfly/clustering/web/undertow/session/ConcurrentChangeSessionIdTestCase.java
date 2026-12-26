/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.clustering.web.undertow.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.undertow.server.HttpServerExchange;
import io.undertow.server.session.SessionConfig;
import io.undertow.server.session.SessionListener;
import io.undertow.server.session.SessionListeners;

import org.junit.Before;
import org.junit.Test;
import org.wildfly.clustering.function.Consumer;
import org.wildfly.clustering.function.Supplier;
import org.wildfly.clustering.session.Session;
import org.wildfly.clustering.session.SessionManager;
import org.wildfly.clustering.session.SessionMetaData;

/**
 * Validates that a session remains accessible to a request while concurrent requests change its identifier.
 */
public class ConcurrentChangeSessionIdTestCase {
    private static final String NAME = "name";
    private static final String VALUE = "value";

    private final Map<String, Session<Map<String, Object>>> sessions = new ConcurrentHashMap<>();
    private final AtomicInteger identifiers = new AtomicInteger();
    // The number of sessions that were created or found, but not closed yet
    private final AtomicInteger open = new AtomicInteger();
    private final SessionListeners listeners = new SessionListeners();
    private final UndertowSessionManager manager = mock(UndertowSessionManager.class);
    private final SessionConfig config = mock(SessionConfig.class);
    private final HttpServerExchange exchange = new HttpServerExchange(null);

    @Before
    public void init() {
        SessionManager<Map<String, Object>> manager = mock(SessionManager.class);
        Supplier<String> identifierFactory = () -> "id" + this.identifiers.incrementAndGet();
        doReturn(identifierFactory).when(manager).getIdentifierFactory();
        doAnswer(invocation -> this.createSession(invocation.getArgument(0))).when(manager).createSession(anyString());
        doAnswer(invocation -> this.findSession(invocation.getArgument(0))).when(manager).findSession(anyString());
        doReturn(manager).when(this.manager).getSessionManager();
        doReturn(this.listeners).when(this.manager).getSessionListeners();

        this.createSession("id0").getAttributes().put(NAME, VALUE);
        this.open.set(0);
    }

    private Session<Map<String, Object>> createSession(String id) {
        Session<Map<String, Object>> session = mock(Session.class);
        SessionMetaData metaData = mock(SessionMetaData.class);
        AtomicBoolean valid = new AtomicBoolean(true);
        Map<String, Object> attributes = new ConcurrentHashMap<>();
        doReturn(Instant.now()).when(metaData).getCreationTime();
        doReturn(Optional.empty()).when(metaData).getLastAccessStartTime();
        doReturn(Optional.empty()).when(metaData).getLastAccess();
        doReturn(Optional.empty()).when(metaData).getMaxIdle();
        doReturn(id).when(session).getId();
        doReturn(metaData).when(session).getMetaData();
        doReturn(new ConcurrentHashMap<>()).when(session).getContext();
        doAnswer(invocation -> valid.get()).when(session).isValid();
        doReturn(attributes).when(session).getAttributes();
        doAnswer(invocation -> {
            valid.set(false);
            this.sessions.remove(id);
            return null;
        }).when(session).invalidate();
        doAnswer(invocation -> this.open.decrementAndGet()).when(session).close();
        this.sessions.put(id, session);
        this.open.incrementAndGet();
        return session;
    }

    private Session<Map<String, Object>> findSession(String id) {
        Session<Map<String, Object>> session = this.sessions.get(id);
        if (session != null) {
            this.open.incrementAndGet();
        }
        return session;
    }

    private UndertowSession getSession(String id) {
        return new DistributableSession(this.manager, this.findSession(id), mock(Consumer.class));
    }

    private void verifyClosed(UndertowSession... sessions) {
        for (UndertowSession session : sessions) {
            session.requestDone(this.exchange);
        }
        assertEquals(0, this.open.get());
    }

    @Test
    public void read() {
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");

        String id = concurrentSession.changeSessionId(this.exchange, this.config);

        assertTrue(session.isValid());
        assertEquals(id, session.getId());
        assertEquals(VALUE, session.getAttribute(NAME));
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void write() {
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");

        concurrentSession.changeSessionId(this.exchange, this.config);
        session.setAttribute(NAME, "updated");

        assertEquals("updated", concurrentSession.getAttribute(NAME));
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void changeAgain() {
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");

        concurrentSession.changeSessionId(this.exchange, this.config);
        String id = session.changeSessionId(this.exchange, this.config);

        assertEquals(Set.of(id), this.sessions.keySet());
        assertEquals(id, concurrentSession.getId());
        assertEquals(VALUE, session.getAttribute(NAME));
        assertEquals(VALUE, concurrentSession.getAttribute(NAME));
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void readAfterSubsequentChanges() {
        UndertowSession session = this.getSession("id0");

        UndertowSession secondSession = this.getSession("id0");
        UndertowSession thirdSession = this.getSession(secondSession.changeSessionId(this.exchange, this.config));
        String id = thirdSession.changeSessionId(this.exchange, this.config);

        assertEquals(id, session.getId());
        assertEquals(VALUE, session.getAttribute(NAME));
        this.verifyClosed(session, secondSession, thirdSession);
    }

    @Test
    public void invalidatedAfterChange() {
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");

        concurrentSession.changeSessionId(this.exchange, this.config);
        concurrentSession.invalidate(null);

        assertFalse(session.isValid());
        assertThrows(IllegalStateException.class, () -> session.getAttribute(NAME));
        assertThrows(IllegalStateException.class, () -> session.changeSessionId(this.exchange, this.config));
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void invalidateAfterChange() {
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");

        concurrentSession.changeSessionId(this.exchange, this.config);
        session.invalidate(null);

        assertFalse(concurrentSession.isValid());
        assertEquals(Set.of(), this.sessions.keySet());
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void changeDuringRead() {
        Session<Map<String, Object>> original = this.sessions.get("id0");
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");
        Map<String, Object> attributes = original.getAttributes();
        // The first read triggers the concurrent change, which reads the attributes as well
        doAnswer(invocation -> {
            concurrentSession.changeSessionId(this.exchange, this.config);
            throw new IllegalStateException();
        }).doReturn(attributes).when(original).getAttributes();

        assertEquals(VALUE, session.getAttribute(NAME));
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void changeDuringRelocation() {
        SessionManager<Map<String, Object>> manager = this.manager.getSessionManager();
        UndertowSession session = this.getSession("id0");
        UndertowSession firstSession = this.getSession("id0");
        String id = firstSession.changeSessionId(this.exchange, this.config);
        UndertowSession concurrentSession = this.getSession(id);
        doAnswer(invocation -> {
            concurrentSession.changeSessionId(this.exchange, this.config);
            return null;
        }).when(manager).findSession(id);

        assertTrue(session.isValid());
        assertEquals(VALUE, session.getAttribute(NAME));
        assertEquals(concurrentSession.getId(), session.getId());
        this.verifyClosed(session, firstSession, concurrentSession);
    }

    @Test(timeout = 10000)
    public void changeDuringInvalidate() {
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");
        List<Object> values = new ArrayList<>();
        this.listeners.addSessionListener(new SessionListener() {
            @Override
            public void sessionDestroyed(io.undertow.server.session.Session destroyedSession, HttpServerExchange exchange, SessionDestroyedReason reason) {
                concurrentSession.changeSessionId(exchange, ConcurrentChangeSessionIdTestCase.this.config);
                // Listeners can read the session
                values.add(destroyedSession.getAttribute(NAME));
            }
        });

        session.invalidate(this.exchange);

        assertEquals(List.of(VALUE), values);
        assertFalse(concurrentSession.isValid());
        assertEquals(Set.of(), this.sessions.keySet());
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void readAfterInvalidate() {
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");

        concurrentSession.changeSessionId(this.exchange, this.config);
        session.invalidate(this.exchange);

        assertFalse(session.isValid());
        assertThrows(IllegalStateException.class, () -> session.getAttribute(NAME));
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void readAfterRequestDone() {
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");

        session.requestDone(this.exchange);
        concurrentSession.changeSessionId(this.exchange, this.config);

        assertThrows(IllegalStateException.class, () -> session.getAttribute(NAME));
        this.verifyClosed(concurrentSession);
    }

    @Test
    public void changeAfterRequestDone() {
        UndertowSession session = this.getSession("id0");

        session.requestDone(this.exchange);

        assertThrows(IllegalStateException.class, () -> session.changeSessionId(this.exchange, this.config));
        assertEquals(Set.of("id0"), this.sessions.keySet());
        this.verifyClosed();
    }

    @Test
    public void relocateByOtherThreadOfSameRequest() {
        Session<Map<String, Object>> original = this.sessions.get("id0");
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");

        concurrentSession.changeSessionId(this.exchange, this.config);
        doAnswer(invocation -> {
            doReturn(false).when(original).isValid();
            // Relocates the session before the outer invocation does
            assertEquals(VALUE, session.getAttribute(NAME));
            return false;
        }).when(original).isValid();

        assertTrue(session.isValid());
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void requestDoneWhenSessionCannotBeFound() {
        SessionManager<Map<String, Object>> manager = this.manager.getSessionManager();
        UndertowSession session = this.getSession("id0");
        UndertowSession concurrentSession = this.getSession("id0");

        String id = concurrentSession.changeSessionId(this.exchange, this.config);
        doThrow(new RuntimeException("expected")).when(manager).findSession(id);

        assertFalse(session.isValid());
        this.verifyClosed(session, concurrentSession);
    }

    @Test
    public void changeSimultaneously() throws Exception {
        int concurrency = 4;
        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        try {
            String id = "id0";
            for (int i = 0; i < 200; ++i) {
                CyclicBarrier barrier = new CyclicBarrier(concurrency);
                List<UndertowSession> requests = new ArrayList<>(concurrency);
                List<Future<String>> results = new ArrayList<>(concurrency);
                for (int j = 0; j < concurrency; ++j) {
                    UndertowSession session = this.getSession(id);
                    requests.add(session);
                    results.add(executor.submit(() -> {
                        barrier.await();
                        return session.changeSessionId(this.exchange, this.config);
                    }));
                }
                for (Future<String> result : results) {
                    result.get(10, TimeUnit.SECONDS);
                }
                assertEquals(1, this.sessions.size());
                id = this.sessions.keySet().iterator().next();
                for (UndertowSession session : requests) {
                    assertEquals(id, session.getId());
                    assertEquals(VALUE, session.getAttribute(NAME));
                }
                this.verifyClosed(requests.toArray(UndertowSession[]::new));
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
