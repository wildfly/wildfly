/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.clustering.web.undertow.session;

import io.undertow.server.HttpServerExchange;
import io.undertow.server.session.SessionConfig;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.wildfly.clustering.function.Consumer;
import org.wildfly.clustering.session.Session;
import org.wildfly.clustering.web.undertow.logging.UndertowClusteringLogger;

/**
 * A distributable {@link io.undertow.server.session.Session} suitable for use by a request thread.
 * @author Paul Ferraro
 */
public class DistributableSession extends AbstractDistributableSession {
    private final UndertowSessionManager manager;
    private final Consumer<HttpServerExchange> closeTask;
    private final Instant startTime;
    private final RelocatableSession session;

    public DistributableSession(UndertowSessionManager manager, Session<Map<String, Object>> session, Consumer<HttpServerExchange> closeTask) {
        this(manager, new RelocatableSession(manager, session), closeTask, session.getMetaData().getLastAccessStartTime().isEmpty() ? session.getMetaData().getCreationTime() : Instant.now());
    }

    private DistributableSession(UndertowSessionManager manager, RelocatableSession session, Consumer<HttpServerExchange> closeTask, Instant startTime) {
        super(manager, session);
        this.manager = manager;
        this.session = session;
        this.closeTask = closeTask;
        this.startTime = startTime;
    }

    @Override
    public boolean isValid() {
        if (this.session.isValid()) return true;
        // Undertow does not trigger requestDone(...) for invalid sessions
        this.close(null);
        return false;
    }

    @Override
    public void requestDone(HttpServerExchange exchange) {
        this.session.close(completeSession -> {
            // Session must be closed, even if invalid
            try (Session<?> session = completeSession) {
                if (session.isValid()) {
                    // According to §7.6 of the servlet specification:
                    // The session is considered to be accessed when a request that is part of the session is first handled by the servlet container.
                    session.getMetaData().setLastAccess(this.startTime, Instant.now());
                }
            } catch (Throwable e) {
                // Don't propagate exceptions at the stage, since response was already committed
                UndertowClusteringLogger.ROOT_LOGGER.warn(e.getLocalizedMessage(), e);
            } finally {
                this.closeTask.accept(exchange);
            }
        });
    }

    @Override
    public void invalidate(HttpServerExchange exchange) {
        try {
            super.invalidate(exchange);
            // A concurrent request can change the session identifier while listeners are notified
            this.session.invalidate();
        } finally {
            // Undertow does not trigger requestDone(...) for invalidated sessions
            // Therefore session must be closed here
            this.close(exchange);
        }
    }

    @Override
    public String changeSessionId(HttpServerExchange exchange, SessionConfig config) {
        String newId = this.manager.getSessionManager().getIdentifierFactory().get();
        Optional<String> oldId = this.session.changeId(newId);
        if (oldId.isEmpty()) {
            String currentId = this.getId();
            this.close(exchange);
            throw UndertowClusteringLogger.ROOT_LOGGER.sessionIsInvalid(currentId);
        }
        config.setSessionId(exchange, newId);

        this.manager.getSessionListeners().sessionIdChanged(this, oldId.get());
        return newId;
    }

    @Override
    public long getCreationTime() {
        try {
            return super.getCreationTime();
        } catch (IllegalStateException e) {
            this.close(null);
            throw e;
        }
    }

    @Override
    public long getLastAccessedTime() {
        try {
            return super.getLastAccessedTime();
        } catch (IllegalStateException e) {
            this.close(null);
            throw e;
        }
    }

    @Override
    public int getMaxInactiveInterval() {
        try {
            return super.getMaxInactiveInterval();
        } catch (IllegalStateException e) {
            this.close(null);
            throw e;
        }
    }

    @Override
    public void setMaxInactiveInterval(int interval) {
        try {
            super.setMaxInactiveInterval(interval);
        } catch (IllegalStateException e) {
            this.close(null);
            throw e;
        }
    }

    @Override
    public Set<String> getAttributeNames() {
        try {
            return super.getAttributeNames();
        } catch (IllegalStateException e) {
            this.close(null);
            throw e;
        }
    }

    @Override
    public Object getAttribute(String name) {
        try {
            return super.getAttribute(name);
        } catch (IllegalStateException e) {
            this.close(null);
            throw e;
        }
    }

    @Override
    public Object setAttribute(String name, Object value) {
        try {
            return super.setAttribute(name, value);
        } catch (IllegalStateException e) {
            this.close(null);
            throw e;
        }
    }

    @Override
    public Object removeAttribute(String name) {
        try {
            return super.removeAttribute(name);
        } catch (IllegalStateException e) {
            this.close(null);
            throw e;
        }
    }

    private void close(HttpServerExchange exchange) {
        this.session.close(session -> {
            try {
                Consumer.close().accept(session);
            } finally {
                // Ensure close task is run
                this.closeTask.accept(exchange);
            }
        });
    }
}
