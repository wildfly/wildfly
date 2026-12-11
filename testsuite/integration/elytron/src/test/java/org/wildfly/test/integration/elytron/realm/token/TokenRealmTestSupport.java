/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.apache.http.HttpStatus.SC_OK;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.jboss.as.test.shared.PermissionUtils.createPermissionsXmlAsset;
import static org.junit.Assert.assertEquals;

import java.net.URL;
import java.util.List;

import org.jboss.as.test.integration.security.common.Utils;
import org.jboss.as.test.integration.security.common.servlets.PrincipalPrintingServlet;
import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.asset.StringAsset;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.wildfly.security.permission.ElytronPermission;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.MechanismConfiguration;
import org.wildfly.test.security.common.elytron.SimpleHttpAuthenticationFactory;
import org.wildfly.test.security.common.elytron.SimpleSecurityDomain;
import org.wildfly.test.undertow.common.UndertowApplicationSecurityDomain;

/**
 * Common application deployment and HTTP bearer-authentication wiring for token tests.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
final class TokenRealmTestSupport {

    private TokenRealmTestSupport() {
    }

    static WebArchive indexDeployment(String name, String content) {
        return ShrinkWrap.create(WebArchive.class, name + ".war")
                .add(new StringAsset(content), "index.html")
                .addAsWebInfResource(TokenRealmTestSupport.class.getPackage(), "token-realm-web.xml", "web.xml")
                .addAsWebInfResource(Utils.getJBossWebXmlAsset(name), "jboss-web.xml");
    }

    // Keep endpoint observations at the call site; only the repeated application-principal check is shared.
    static void assertPrincipal(URL deploymentUrl, String token, String expected) throws Exception {
        assertEquals(expected, makeCallWithTokenAuthn(principalUrl(deploymentUrl), token, SC_OK));
    }

    static WebArchive authorizationDeployment(String deploymentName, String domainName) {
        return ShrinkWrap.create(WebArchive.class, deploymentName + ".war")
                .addClass(TokenRealmAuthorizationServlet.class)
                .addAsWebInfResource(TokenRealmTestSupport.class.getPackage(),
                        "token-realm-authorization-web.xml", "web.xml")
                .addAsWebInfResource(Utils.getJBossWebXmlAsset(domainName), "jboss-web.xml")
                .addAsManifestResource(createPermissionsXmlAsset(new ElytronPermission("getSecurityDomain")), "permissions.xml");
    }

    static WebArchive deployment(String name) {
        return ShrinkWrap.create(WebArchive.class, name + ".war")
                .addClass(PrincipalPrintingServlet.class)
                .addAsWebInfResource(TokenRealmTestSupport.class.getPackage(), "token-realm-web.xml", "web.xml")
                .addAsWebInfResource(Utils.getJBossWebXmlAsset(name), "jboss-web.xml");
    }

    static URL principalUrl(URL deploymentUrl) throws Exception {
        return new URL(deploymentUrl.toExternalForm() + PrincipalPrintingServlet.SERVLET_PATH.substring(1));
    }

    static void addHttpAuthentication(List<ConfigurableElement> elements, String name) {
        elements.add(SimpleSecurityDomain.builder().withName(name)
                .withDefaultRealm(name)
                .withPermissionMapper("default-permission-mapper")
                .withRealms(SimpleSecurityDomain.SecurityDomainRealm.builder().withRealm(name)
                        .withRoleDecoder("groups-to-roles").build())
                .build());
        elements.add(SimpleHttpAuthenticationFactory.builder().withName(name)
                .withHttpServerMechanismFactory("global")
                .withSecurityDomain(name)
                .addMechanismConfiguration(MechanismConfiguration.builder()
                        .withMechanismName("BEARER_TOKEN").build())
                .build());
        elements.add(UndertowApplicationSecurityDomain.builder().withName(name).httpAuthenticationFactory(name).build());
    }
}
