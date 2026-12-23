/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.apache.http.HttpStatus.SC_OK;

import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.wildfly.security.x500.GeneralName;
import org.wildfly.security.x500.cert.SelfSignedX509CertificateAndSigningKey;

/**
 * JWKS scenario support with independent remote, default and local signing keys and explicit per-path responses.
 * Trusted, untrusted and mismatched-host listeners isolate certificate policy; a fourth listener can be stopped independently.
 * Fresh paths isolate the validator's URL-keyed cache so contact assertions cannot be satisfied by an earlier cached key set.
 * Common endpoint support owns HTTP/TLS observations and connections; the setup task owns listeners and generated files.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
final class JwksTestSupport implements AutoCloseable {
    static final String PRINCIPAL = "remote-user@wildfly.org";
    static final String FIRST_KEY_ID = "first-remote-signer";
    static final String SECOND_KEY_ID = "second-remote-signer";
    static final String LOCAL_ONLY_KEY_ID = "local-only-signer";

    private final Map<String, TokenEndpoint> endpoints = new LinkedHashMap<>();
    private Path trustStore;
    private KeyPair firstKeys;
    private KeyPair secondKeys;
    private KeyPair defaultKeys;
    private KeyPair localKeys;
    private long expiresAt;

    void start(TokenEndpointSetupTask owner, String host, String name, String password) throws Exception {
        owner.own(this);
        trustStore = owner.directory(name + "-").resolve("trust.p12");
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        firstKeys = generator.generateKeyPair();
        secondKeys = generator.generateKeyPair();
        defaultKeys = generator.generateKeyPair();
        localKeys = generator.generateKeyPair();
        expiresAt = Instant.now().getEpochSecond() + 3600;
        SelfSignedX509CertificateAndSigningKey trusted = TlsTestSupport.identity(new GeneralName.IPAddress(host));
        SelfSignedX509CertificateAndSigningKey untrusted = TlsTestSupport.identity(new GeneralName.IPAddress(host));
        SelfSignedX509CertificateAndSigningKey mismatch = TlsTestSupport.identity(new GeneralName.DNSName("unrelated.wildfly.test"));
        TlsTestSupport.trustStore(trustStore, password, trusted, mismatch);
        startListener(owner, host, "trusted", trusted, password);
        startListener(owner, host, "untrusted", untrusted, password);
        startListener(owner, host, "hostname", mismatch, password);
        startListener(owner, host, "unavailable", trusted, password);
    }

    private void startListener(TokenEndpointSetupTask owner, String host, String name,
            SelfSignedX509CertificateAndSigningKey identity, String password) throws Exception {
        TokenEndpoint endpoint = new TokenEndpoint();
        endpoints.put(name, endpoint);
        owner.start(endpoint, host, TlsTestSupport.serverContext(identity, password));
    }

    Path trustStore() {
        return trustStore;
    }

    KeyPair firstKeys() {
        return firstKeys;
    }

    KeyPair secondKeys() {
        return secondKeys;
    }

    KeyPair defaultKeys() {
        return defaultKeys;
    }

    KeyPair localKeys() {
        return localKeys;
    }

    String url(String path) {
        return endpoint(path).url("/" + path);
    }

    void serveKeys(String path) {
        // This allowlist scenario publishes the same key as the local map; only adding jku should cause rejection.
        respond(path, SC_OK, "no-allowlist".equals(path)
                ? "{\"keys\":[" + JwtTestSupport.jwk(FIRST_KEY_ID, localKeys) + "]}" : jwks());
    }

    void respond(String path, int status, String body) {
        endpoint(path).respond("/" + path, status, body);
    }

    String jwks() {
        return "{\"keys\":[" + JwtTestSupport.jwk(FIRST_KEY_ID, firstKeys) + ","
                + JwtTestSupport.jwk(SECOND_KEY_ID, secondKeys) + "]}";
    }

    String token(String path, String keyId, KeyPair signer) throws Exception {
        String header = JwtTestSupport.header(keyId, path == null ? null : url(path), "RS256");
        String claims = "{\"username\":\"" + PRINCIPAL + "\",\"iss\":\"" + JwtTestSupport.ISSUER
                + "\",\"aud\":\"" + JwtTestSupport.AUDIENCE + "\",\"exp\":" + expiresAt + ",\"groups\":[\"userA\"]}";
        return JwtTestSupport.signed(header, claims, signer.getPrivate(), "RS256");
    }

    int requestCount(String path) {
        return endpoint(path).requestCount("/" + path);
    }

    int nonGetRequestCount() {
        return endpoints.values().stream().mapToInt(endpoint -> (int) endpoint.recordedRequests().stream()
                .filter(request -> !"GET".equals(request.method())).count()).sum();
    }

    int tlsAttemptCount(String path) {
        return endpoint(path).tlsAttemptCount();
    }

    void stopListener(String path) throws Exception {
        endpoint(path).stopListener();
    }

    void assertConfigured() {
        endpoints.values().forEach(TokenEndpoint::assertConfigured);
    }

    void reset() {
        endpoints.values().forEach(TokenEndpoint::reset);
    }

    private TokenEndpoint endpoint(String path) {
        // Path prefixes select TLS identities or the stoppable listener; ordinary fresh paths share the trusted listener.
        if (path.startsWith("unavailable")) {
            return endpoints.get("unavailable");
        }
        if (path.startsWith("untrusted-")) {
            return endpoints.get("untrusted");
        }
        if (path.startsWith("hostname-")) {
            return endpoints.get("hostname");
        }
        return endpoints.get("trusted");
    }

    @Override
    public void close() {
        endpoints.clear();
        firstKeys = null;
        secondKeys = null;
        defaultKeys = null;
        localKeys = null;
        trustStore = null;
    }
}
