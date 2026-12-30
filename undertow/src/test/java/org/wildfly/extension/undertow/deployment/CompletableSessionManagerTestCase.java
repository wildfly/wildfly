/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.undertow.deployment;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.undertow.server.HttpServerExchange;
import io.undertow.server.session.Session;
import io.undertow.server.session.SessionConfig;
import io.undertow.server.session.SessionManager;
import io.undertow.servlet.api.Deployment;
import io.undertow.servlet.handlers.ServletRequestContext;
import io.undertow.servlet.spec.HttpSessionImpl;

import org.junit.Before;
import org.junit.Test;
import org.wildfly.extension.undertow.deployment.ControlPointDeploymentInfoConfigurator.CompletableSessionManager;

/**
 * Validates which session a request refers to after it creates or finds a session. Only that session is completed at the end of the request.
 */
public class CompletableSessionManagerTestCase {
    private final SessionConfig config = mock(SessionConfig.class);
    private final SessionManager manager = mock(SessionManager.class);
    private final Session session = mock(Session.class);
    private final HttpSessionImpl requestSession = HttpSessionImpl.forSession(this.session, null, false);
    private final HttpServerExchange exchange = new HttpServerExchange(null);
    private final ServletRequestContext context = new ServletRequestContext(mock(Deployment.class), null, null, null);
    private final SessionManager completableManager = new CompletableSessionManager(this.manager);

    @Before
    public void init() {
        this.exchange.putAttachment(ServletRequestContext.ATTACHMENT_KEY, this.context);
        this.context.setSession(this.requestSession);
        when(this.manager.createSession(this.exchange, this.config)).thenReturn(mock(Session.class));
        when(this.manager.getSession(this.exchange, this.config)).thenReturn(mock(Session.class));
    }

    @Test
    public void createSessionAfterConcurrentInvalidate() {
        when(this.session.isInvalid()).thenReturn(true);

        assertNotNull(this.completableManager.createSession(this.exchange, this.config));
        assertNull(this.context.getSession());
    }

    @Test
    public void createSessionKeepsValidSession() {
        assertNotNull(this.completableManager.createSession(this.exchange, this.config));
        assertSame(this.requestSession, this.context.getSession());
    }

    @Test
    public void getSessionAfterConcurrentInvalidate() {
        when(this.session.isInvalid()).thenReturn(true);

        assertNotNull(this.completableManager.getSession(this.exchange, this.config));
        assertNull(this.context.getSession());
    }

    @Test
    public void getSessionKeepsValidSession() {
        assertNotNull(this.completableManager.getSession(this.exchange, this.config));
        assertSame(this.requestSession, this.context.getSession());
    }

    @Test
    public void createSessionWithoutServletRequest() {
        HttpServerExchange exchange = new HttpServerExchange(null);
        when(this.manager.createSession(exchange, this.config)).thenReturn(mock(Session.class));

        assertNotNull(this.completableManager.createSession(exchange, this.config));
    }
}
