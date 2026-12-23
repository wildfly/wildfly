/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import java.io.IOException;
import java.io.PrintWriter;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.wildfly.security.auth.server.SecurityDomain;
import org.wildfly.security.authz.Attributes;

/**
 * Reports token identity attributes and servlet roles after bearer authentication.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
@WebServlet(urlPatterns = { "/identity", "/user", "/audit", "/admin" })
public class TokenRealmAuthorizationServlet extends HttpServlet {

    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("text/plain");
        PrintWriter writer = response.getWriter();
        if ("/identity".equals(request.getServletPath())) {
            writer.println("principal=" + request.getUserPrincipal().getName());
            Attributes attributes = SecurityDomain.getCurrent().getCurrentSecurityIdentity().getAttributes();
            for (String attribute : new String[] { "department", "projects", "groups" }) {
                writer.println(attribute + "=" + String.join(",", attributes.get(attribute)));
            }
            for (String role : new String[] { "userA", "auditor", "admin" }) {
                writer.println(role + "=" + request.isUserInRole(role));
            }
        } else {
            writer.print(request.getUserPrincipal().getName());
        }
    }
}
