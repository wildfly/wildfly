/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.clustering.web.undertow.session;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import org.wildfly.clustering.function.Consumer;
import org.wildfly.clustering.function.Function;
import org.wildfly.clustering.server.util.BlockingReference;
import org.wildfly.clustering.server.util.Reference;
import org.wildfly.clustering.session.Session;
import org.wildfly.clustering.session.SessionMetaData;
import org.wildfly.clustering.web.undertow.logging.UndertowClusteringLogger;

/**
 * References the session of a request, and follows this session when a concurrent request changes its identifier.
 * Changing the identifier of a session replaces it with a copy. The current identifier is kept in the local context, which is shared by the original session and its copies.
 * No lock is held while a reader is applied to the session, since session listeners can access the session recursively.
 */
class RelocatableSession implements Reference<Session<Map<String, Object>>> {
    private static final String CURRENT_ID_ATTRIBUTE = RelocatableSession.class.getName() + ".currentId";

    private final UndertowSessionManager manager;
    // Guards writes of the fields below
    private final Lock lock = new ReentrantLock();
    private volatile Session<Map<String, Object>> session;
    private boolean closed = false;

    RelocatableSession(UndertowSessionManager manager, Session<Map<String, Object>> session) {
        this.manager = manager;
        this.session = session;
    }

    @Override
    public Reader<Session<Map<String, Object>>> getReader() {
        return new RelocatingReader<>(Function.identity());
    }

    /**
     * Indicates whether this session is valid, regardless of any change to its identifier.
     * @return true, if this session is valid, false otherwise.
     */
    boolean isValid() {
        Session<Map<String, Object>> session = this.session;
        while (!session.isValid()) {
            if (!this.relocate(session)) return false;
            session = this.session;
        }
        return true;
    }

    /**
     * Changes the identifier of this session.
     * @param newId the new identifier
     * @return the previous identifier, or empty if this session is not valid, or already closed
     */
    Optional<String> changeId(String newId) {
        this.lock.lock();
        try {
            while (!this.closed && this.isValid()) {
                Session<Map<String, Object>> oldSession = this.session;
                Optional<Session<Map<String, Object>>> newSession = this.copy(oldSession, newId);
                if (newSession.isPresent()) {
                    this.session = newSession.get();
                    return Optional.of(oldSession.getId());
                }
            }
            return Optional.empty();
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * Invalidates this session, including any copy created by a concurrent request.
     */
    void invalidate() {
        while (this.isValid()) {
            this.session.invalidate();
        }
    }

    /**
     * Applies the specified task to the referenced session, unless this reference was already closed.
     * The specified task is responsible for closing the session. A closed reference no longer follows its session.
     * @param task the task to perform on close
     */
    void close(java.util.function.Consumer<Session<Map<String, Object>>> task) {
        this.lock.lock();
        try {
            if (this.closed) return;
            this.closed = true;
        } finally {
            this.lock.unlock();
        }
        task.accept(this.session);
    }

    /**
     * Replaces the specified invalid session with the session of the current identifier.
     * @return true, if this reference now refers to a different session, false otherwise.
     */
    private boolean relocate(Session<Map<String, Object>> invalidSession) {
        this.lock.lock();
        try {
            if (this.session != invalidSession) return true;
            if (this.closed) return false;
            Session<Map<String, Object>> currentSession = this.findCurrentSession(invalidSession);
            if (currentSession == null) return false;
            this.session = currentSession;
            Consumer.close().accept(invalidSession);
            return true;
        } finally {
            this.lock.unlock();
        }
    }

    private Session<Map<String, Object>> findCurrentSession(Session<Map<String, Object>> invalidSession) {
        BlockingReference<String> currentId = (BlockingReference<String>) invalidSession.getContext().get(CURRENT_ID_ATTRIBUTE);
        if (currentId == null) return null;
        String previousId = invalidSession.getId();
        String id = currentId.getReader().get();
        // The identifier can change again before the session is found
        while (!id.equals(previousId)) {
            Session<Map<String, Object>> session = this.findSession(id);
            if (session != null) return session;
            previousId = id;
            id = currentId.getReader().get();
        }
        return null;
    }

    private Session<Map<String, Object>> findSession(String id) {
        try {
            return this.manager.getSessionManager().findSession(id);
        } catch (RuntimeException e) {
            // Handle as an invalid session, so that the original session is still closed
            UndertowClusteringLogger.ROOT_LOGGER.warn(e.getLocalizedMessage(), e);
            return null;
        }
    }

    /**
     * Replaces the specified session with a copy using the specified identifier.
     * @return the copy, or empty if the specified session was invalidated by a concurrent request
     */
    private Optional<Session<Map<String, Object>>> copy(Session<Map<String, Object>> session, String newId) {
        BlockingReference<String> currentId = (BlockingReference<String>) session.getContext().computeIfAbsent(CURRENT_ID_ATTRIBUTE, key -> BlockingReference.of(session.getId()));
        AtomicReference<Session<Map<String, Object>>> result = new AtomicReference<>();
        // Concurrent requests share this reference, thus only one of them can copy a given session
        currentId.getWriter().getAndUpdate(id -> {
            if (!session.isValid()) return id;
            result.setPlain(this.copyAndInvalidate(session, newId));
            return newId;
        });
        return Optional.ofNullable(result.getPlain());
    }

    private Session<Map<String, Object>> copyAndInvalidate(Session<Map<String, Object>> session, String newId) {
        Session<Map<String, Object>> newSession = this.manager.getSessionManager().createSession(newId);
        try {
            SessionMetaData metaData = session.getMetaData();
            newSession.getAttributes().putAll(session.getAttributes());
            SessionMetaData newMetaData = newSession.getMetaData();
            metaData.getMaxIdle().ifPresent(newMetaData::setMaxIdle);
            metaData.getLastAccess().ifPresent(newMetaData::setLastAccess);
            newSession.getContext().putAll(session.getContext());
            session.invalidate();
            return newSession;
        } catch (RuntimeException | Error e) {
            newSession.invalidate();
            throw e;
        } finally {
            Consumer.close().accept(newSession.isValid() ? session : newSession);
        }
    }

    /**
     * Applies a function to the referenced session, and repeats this if a concurrent request changes the identifier meanwhile.
     */
    private class RelocatingReader<V> implements Reader<V> {
        private final java.util.function.Function<? super Session<Map<String, Object>>, ? extends V> mapper;

        RelocatingReader(java.util.function.Function<? super Session<Map<String, Object>>, ? extends V> mapper) {
            this.mapper = mapper;
        }

        @Override
        public V get() {
            while (true) {
                RelocatableSession.this.isValid();
                Session<Map<String, Object>> session = RelocatableSession.this.session;
                try {
                    return this.mapper.apply(session);
                } catch (IllegalStateException e) {
                    if (session.isValid() || !RelocatableSession.this.relocate(session)) throw e;
                }
            }
        }

        @Override
        public <R> Reader<R> map(java.util.function.Function<? super V, ? extends R> mapper) {
            return new RelocatingReader<>(this.mapper.andThen(mapper));
        }
    }
}
