/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.clustering.web.undertow.session;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;

import io.undertow.UndertowMessages;
import io.undertow.server.HttpServerExchange;
import io.undertow.server.session.SessionConfig;
import io.undertow.server.session.SessionListeners;
import io.undertow.util.AttachmentKey;

import org.jboss.logging.Logger;
import org.wildfly.clustering.function.BiConsumer;
import org.wildfly.clustering.function.BiFunction;
import org.wildfly.clustering.function.Consumer;
import org.wildfly.clustering.function.Function;
import org.wildfly.clustering.function.Predicate;
import org.wildfly.clustering.function.Supplier;
import org.wildfly.clustering.function.UnaryOperator;
import org.wildfly.clustering.session.IdentifierMarshaller;
import org.wildfly.clustering.session.ImmutableSession;
import org.wildfly.clustering.session.Session;
import org.wildfly.clustering.session.SessionManager;
import org.wildfly.clustering.session.SessionMetaData;
import org.wildfly.clustering.web.undertow.UndertowIdentifierSerializerProvider;
import org.wildfly.clustering.web.undertow.logging.UndertowClusteringLogger;

/**
 * Adapts a distributable {@link SessionManager} to an Undertow {@link io.undertow.server.session.SessionManager}.
 * @author Paul Ferraro
 */
public class DistributableSessionManager implements UndertowSessionManager {
    private static final Logger LOGGER = Logger.getLogger(DistributableSessionManager.class);
    private static final IdentifierMarshaller IDENTIFIER_MARSHALLER = new UndertowIdentifierSerializerProvider().getMarshaller();
    private static final Predicate<String> REQUESTED_IDENTIFIER = Objects::nonNull;
    // If requested session id contains invalid characters, then session cannot exist
    private static final Predicate<String> VALID_IDENTIFIER = REQUESTED_IDENTIFIER.and(IDENTIFIER_MARSHALLER::validate);
    private static final Predicate<Session<Map<String, Object>>> EXISTING_SESSION = Objects::nonNull;
    private static final Predicate<Session<Map<String, Object>>> VALID_SESSION = EXISTING_SESSION.and(ImmutableSession.VALID);
    // If session exists, verify that it was not invalidated by a concurrent thread
    private static final UnaryOperator<Session<Map<String, Object>>> VALIDATE_SESSION = UnaryOperator.when(VALID_SESSION, UnaryOperator.identity(), UnaryOperator.of(Consumer.close(), Supplier.of(null)));
    private static final UnaryOperator<Session<Map<String, Object>>> REQUIRE_SESSION = UnaryOperator.when(EXISTING_SESSION, UnaryOperator.identity(), UnaryOperator.of(Consumer.<Session<Map<String, Object>>>of().thenThrow(IllegalStateException::new), Supplier.of(null)));

    private final AttachmentKey<DetachableSession> key = AttachmentKey.create(DetachableSession.class);
    private final String deploymentName;
    private final SessionListeners listeners;
    private final SessionManager<Map<String, Object>> manager;
    private final RecordableSessionManagerStatistics statistics;
    private final StampedLock lifecycleLock = new StampedLock();
    private final AtomicLong lifecycleStamp = new AtomicLong(0L);
    private final BiFunction<SessionConfig, HttpServerExchange, Session<Map<String, Object>>> createSession;
    private final BiFunction<SessionConfig, HttpServerExchange, Session<Map<String, Object>>> findSession;

    // Matches io.undertow.server.session.InMemorySessionManager
    private volatile int defaultSessionTimeout = 30 * 60;

    public DistributableSessionManager(DistributableSessionManagerConfiguration config) {
        this.deploymentName = config.getDeploymentName();
        this.manager = config.getSessionManager();
        this.listeners = config.getSessionListeners();
        this.statistics = config.getStatistics();

        Function<String, Session<Map<String, Object>>> createSession = this.manager::createSession;
        // Ignore SessionConfig and return identifier from factory
        BiFunction<SessionConfig, HttpServerExchange, String> createSessionId = BiConsumer.<SessionConfig, HttpServerExchange>of().thenReturn(this.manager.getIdentifierFactory());
        this.createSession = createSession.thenApply(REQUIRE_SESSION).composeBinary(createSessionId);

        Function<String, Session<Map<String, Object>>> findSession = this.manager::findSession;
        // Use identifier from SessionConfig
        BiFunction<SessionConfig, HttpServerExchange, String> requestSessionId = SessionConfig::findSessionId;
        // If session identifier from SessionConfig is invalid just return null
        this.findSession = Function.when(VALID_IDENTIFIER, findSession.thenApply(VALIDATE_SESSION), Function.of(null)).composeBinary(requestSessionId);
    }

    @Override
    public SessionListeners getSessionListeners() {
        return this.listeners;
    }

    @Override
    public SessionManager<Map<String, Object>> getSessionManager() {
        return this.manager;
    }

    @Override
    public void start() {
        long stamp = this.lifecycleStamp.getAndSet(0L);
        if (StampedLock.isWriteLockStamp(stamp)) {
            this.lifecycleLock.unlockWrite(stamp);
        }
        this.manager.start();
        if (this.statistics != null) {
            this.statistics.reset();
        }
    }

    @Override
    public void stop() {
        try {
            this.lifecycleStamp.set(this.lifecycleLock.tryWriteLock(60, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        this.manager.stop();
    }

    private Consumer<HttpServerExchange> getSessionCloseTask(HttpServerExchange exchange) {
        StampedLock lock = this.lifecycleLock;
        long stamp = lock.tryReadLock();
        if (!StampedLock.isReadLockStamp(stamp)) {
            throw UndertowClusteringLogger.ROOT_LOGGER.sessionManagerStopped();
        }
        AttachmentKey<DetachableSession> key = this.key;
        AtomicLong stampRef = new AtomicLong(stamp);
        AtomicReference<HttpServerExchange> exchangeRef = new AtomicReference<>(exchange);
        return new Consumer<>() {
            @Override
            public void accept(HttpServerExchange ignored) {
                try {
                    // Ensure we only unlock once.
                    long stamp = stampRef.getAndSet(0L);
                    if (StampedLock.isReadLockStamp(stamp)) {
                        lock.unlockRead(stamp);
                    }
                } finally {
                    // Session can be closed without an exchange, e.g. when it was invalidated by a concurrent request
                    HttpServerExchange requestExchange = exchangeRef.getAndSet(null);
                    if (requestExchange != null) {
                        requestExchange.removeAttachment(key);
                    }
                }
            }
        };
    }

    @Override
    public io.undertow.server.session.Session createSession(HttpServerExchange exchange, SessionConfig config) {
        if (exchange.isResponseStarted()) { // Should match the condition in io.undertow.servlet.spec.HttpServletResponseImpl#isCommitted()
            // Return single-use session to be garbage collected at the end of the request
            io.undertow.server.session.Session session = new OrphanSession(this, this.manager.getIdentifierFactory().get());
            session.setMaxInactiveInterval(this.defaultSessionTimeout);
            return session;
        }

        io.undertow.server.session.Session session = this.getSession(exchange, config, this.createSession);
        try {
            this.listeners.sessionCreated(session, exchange);
        } catch (RuntimeException | Error e) {
            LOGGER.warn(e.getLocalizedMessage(), e);
        }
        return session;
    }

    @Override
    public io.undertow.server.session.Session getSession(HttpServerExchange exchange, SessionConfig config) {
        // Handle redundant calls to getSession(...) for the same request
        if (exchange != null) {
            io.undertow.server.session.Session session = exchange.getAttachment(this.key);
            if (session != null) {
                return session;
            }
        }
        return this.getSession(exchange, config, this.findSession);
    }

    private io.undertow.server.session.Session getSession(HttpServerExchange exchange, SessionConfig config, BiFunction<SessionConfig, HttpServerExchange, Session<Map<String, Object>>> sessionFactory) {
        if (config == null) {
            throw UndertowMessages.MESSAGES.couldNotFindSessionCookieConfig();
        }
        Consumer<HttpServerExchange> closeTask = this.getSessionCloseTask(exchange);
        try {
            Session<Map<String, Object>> session = sessionFactory.apply(config, exchange);
            try {
                if ((session == null) || !session.isValid()) {
                    try {
                        Consumer.close().accept(session);
                        return null;
                    } finally {
                        closeTask.accept(exchange);
                    }
                }
                // Apply session ID encoding
                config.setSessionId(exchange, session.getId());
                if (this.statistics != null) {
                    SessionMetaData metaData = session.getMetaData();
                    if (metaData.getLastAccessTime().isEmpty()) {
                        this.statistics.record(metaData);
                    }
                }
                DetachableSession result = new DetachableSession(new DistributableSession(this, session, closeTask));
                if (exchange != null) {
                    exchange.putAttachment(this.key, result);
                }
                return result;
            } catch (RuntimeException | Error e) {
                Consumer.close().accept(session);
                throw e;
            }
        } catch (RuntimeException | Error e) {
            closeTask.accept(exchange);
            throw e;
        }
    }

    @Override
    public void setDefaultSessionTimeout(int timeout) {
        this.defaultSessionTimeout = timeout;
    }

    @Override
    public Set<String> getActiveSessions() {
        return this.manager.getStatistics().getActiveSessions();
    }

    @Override
    public Set<String> getAllSessions() {
        return this.manager.getStatistics().getSessions();
    }

    @Override
    public io.undertow.server.session.Session getSession(String sessionId) {
        return VALID_IDENTIFIER.test(sessionId) ? new DetachedSession(this, sessionId) : null;
    }

    @Override
    public String getDeploymentName() {
        return this.deploymentName;
    }

    @Override
    public RecordableSessionManagerStatistics getStatistics() {
        return this.statistics;
    }

    @Override
    public boolean equals(Object object) {
        if (!(object instanceof DistributableSessionManager)) return false;
        DistributableSessionManager manager = (DistributableSessionManager) object;
        return this.deploymentName.equals(manager.getDeploymentName());
    }

    @Override
    public int hashCode() {
        return this.deploymentName.hashCode();
    }

    @Override
    public String toString() {
        return this.deploymentName;
    }
}
