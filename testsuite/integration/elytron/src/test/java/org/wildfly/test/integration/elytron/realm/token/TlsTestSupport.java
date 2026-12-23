/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.ZonedDateTime;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.security.auth.x500.X500Principal;

import org.wildfly.security.x500.GeneralName;
import org.wildfly.security.x500.cert.SelfSignedX509CertificateAndSigningKey;
import org.wildfly.security.x500.cert.SubjectAlternativeNamesExtension;

/**
 * Generated endpoint identities and explicit trust stores; callers choose which identities the validator trusts.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
final class TlsTestSupport {
    private TlsTestSupport() {
    }

    static SelfSignedX509CertificateAndSigningKey identity(GeneralName alternativeName) {
        ZonedDateTime now = ZonedDateTime.now();
        return SelfSignedX509CertificateAndSigningKey.builder()
                .setDn(new X500Principal("CN=Token test endpoint"))
                .setKeyAlgorithmName("RSA").setKeySize(2048).setSignatureAlgorithmName("SHA256withRSA")
                .setNotValidBefore(now.minusDays(1)).setNotValidAfter(now.plusDays(30))
                .addExtension(new SubjectAlternativeNamesExtension(false, List.of(alternativeName))).build();
    }

    static SSLContext serverContext(SelfSignedX509CertificateAndSigningKey identity, String password) throws Exception {
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("server", identity.getSigningKey(), password.toCharArray(),
                new X509Certificate[] { identity.getSelfSignedCertificate() });
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, password.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }

    static void trustStore(Path path, String password, SelfSignedX509CertificateAndSigningKey... identities) throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        for (int i = 0; i < identities.length; i++) {
            trust.setCertificateEntry("trusted-" + i, identities[i].getSelfSignedCertificate());
        }
        try (var out = Files.newOutputStream(path)) {
            trust.store(out, password.toCharArray());
        }
    }
}
