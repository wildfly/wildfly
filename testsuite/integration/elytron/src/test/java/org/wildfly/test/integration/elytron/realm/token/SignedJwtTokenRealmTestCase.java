/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.apache.http.HttpStatus.SC_FORBIDDEN;
import static org.apache.http.HttpStatus.SC_INTERNAL_SERVER_ERROR;
import static org.apache.http.HttpStatus.SC_OK;
import static org.apache.http.HttpStatus.SC_UNAUTHORIZED;
import static org.jboss.as.test.integration.security.common.Utils.makeCallWithTokenAuthn;
import static org.junit.Assert.assertEquals;
import static org.wildfly.test.integration.elytron.realm.token.JwtTestSupport.AUDIENCE;
import static org.wildfly.test.integration.elytron.realm.token.JwtTestSupport.ISSUER;
import static org.wildfly.test.integration.elytron.realm.token.JwtTestSupport.encodedHeader;
import static org.wildfly.test.integration.elytron.realm.token.JwtTestSupport.publicKeyPem;
import static org.wildfly.test.integration.elytron.realm.token.JwtTestSupport.signJwt;
import static org.wildfly.test.integration.elytron.realm.token.TokenRealmTestSupport.addHttpAuthentication;
import static org.wildfly.test.integration.elytron.realm.token.TokenRealmTestSupport.principalUrl;

import java.io.StringReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import javax.security.auth.x500.X500Principal;

import org.jboss.arquillian.container.test.api.Deployment;
import org.jboss.arquillian.container.test.api.OperateOnDeployment;
import org.jboss.arquillian.container.test.api.RunAsClient;
import org.jboss.arquillian.junit.Arquillian;
import org.jboss.arquillian.test.api.ArquillianResource;
import org.jboss.as.arquillian.api.ServerSetup;
import org.jboss.as.arquillian.setup.SnapshotServerSetupTask;
import org.jboss.as.controller.client.ModelControllerClient;
import org.jboss.shrinkwrap.api.spec.WebArchive;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.wildfly.security.x500.cert.SelfSignedX509CertificateAndSigningKey;
import org.wildfly.test.security.common.AbstractElytronSetupTask;
import org.wildfly.test.security.common.elytron.ConfigurableElement;
import org.wildfly.test.security.common.elytron.CredentialReference;
import org.wildfly.test.security.common.elytron.SimpleKeyStore;
import org.wildfly.test.security.common.elytron.TokenRealm;

/**
 * Signed JWT authentication through a management-configured token realm.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
@RunWith(Arquillian.class)
@RunAsClient
@ServerSetup({
        SnapshotServerSetupTask.class,
        SignedJwtTokenRealmTestCase.ServerSetupTask.class
})
public class SignedJwtTokenRealmTestCase {

    private static final String NAME = "signed-jwt-token-realm";
    private static final String CERTIFICATE_REALM = NAME + "-certificate";
    private static final String KEY_MAP_REALM = NAME + "-key-map";
    private static final String CUSTOM_PRINCIPAL_REALM = NAME + "-custom-principal";
    private static final String AUTHORIZATION_DEPLOYMENT = NAME + "-authorization";
    private static final String CUSTOM_PRINCIPAL = "subject-user@wildfly.org";
    private static final String FIRST_KEY_ID = "first-signer";
    private static final String SECOND_KEY_ID = "second-signer";
    private static final String KEY_STORE = NAME + "-key-store";
    private static final String CERTIFICATE_ALIAS = "jwt-signer";
    private static final String STORE_PASSWORD = "test-password";
    private static final String PRINCIPAL = "signed-user@wildfly.org";
    private static final String SECOND_ISSUER = "second-issuer.wildfly.org";
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

    private static KeyPair signingKeys;
    private static KeyPair firstLocalSigningKeys;
    private static KeyPair secondLocalSigningKeys;
    private static PrivateKey certificateSigningKey;
    private static PrivateKey otherCertificateSigningKey;

    /** PEM verification with the default username principal claim. */
    @Deployment(name = NAME)
    public static WebArchive deployment() {
        return TokenRealmTestSupport.deployment(NAME);
    }

    /** Verification through the selected certificate alias in the generated key store. */
    @Deployment(name = CERTIFICATE_REALM)
    public static WebArchive certificateDeployment() {
        return TokenRealmTestSupport.deployment(CERTIFICATE_REALM);
    }

    /** Local kid-to-key selection without a default or remote key source. */
    @Deployment(name = KEY_MAP_REALM)
    public static WebArchive keyMapDeployment() {
        return TokenRealmTestSupport.deployment(KEY_MAP_REALM);
    }

    /** PEM verification using sub as the selected principal claim. */
    @Deployment(name = CUSTOM_PRINCIPAL_REALM)
    public static WebArchive customPrincipalDeployment() {
        return TokenRealmTestSupport.deployment(CUSTOM_PRINCIPAL_REALM);
    }

    /** Servlet identity attributes and role constraints using the PEM realm. */
    @Deployment(name = AUTHORIZATION_DEPLOYMENT)
    public static WebArchive authorizationDeployment() {
        return TokenRealmTestSupport.authorizationDeployment(AUTHORIZATION_DEPLOYMENT, NAME);
    }

    /** Accepts a correctly signed RS256 token using the realm's configured PEM public key. */
    @Test
    @OperateOnDeployment(NAME)
    public void testPemSignature(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, createSignedJwt(), SC_OK));
    }

    /** Exposes scalar and array token attributes, including all groups, to the authenticated application. */
    @Test
    @OperateOnDeployment(AUTHORIZATION_DEPLOYMENT)
    public void testIdentityAttributes(@ArquillianResource URL deploymentUrl) throws Exception {
        Properties identity = identity(deploymentUrl, withAuthorizationClaims(createSignedJwt(), "[\"userA\",\"auditor\"]"));
        assertEquals(PRINCIPAL, identity.getProperty("principal"));
        assertEquals("engineering", identity.getProperty("department"));
        assertEquals("alpha,beta", identity.getProperty("projects"));
        assertEquals("userA,auditor", identity.getProperty("groups"));
    }

    /** Maps token groups to servlet roles and revokes only the removed group's access while preserving the principal. */
    @Test
    @OperateOnDeployment(AUTHORIZATION_DEPLOYMENT)
    public void testRolesAndAccess(@ArquillianResource URL deploymentUrl) throws Exception {
        String token = withAuthorizationClaims(createSignedJwt(), "[\"userA\",\"auditor\"]");
        Properties identity = identity(deploymentUrl, token);
        assertEquals(PRINCIPAL, identity.getProperty("principal"));
        assertEquals("true", identity.getProperty("userA"));
        assertEquals("true", identity.getProperty("auditor"));
        assertEquals("false", identity.getProperty("admin"));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(new URL(deploymentUrl, "user"), token, SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(new URL(deploymentUrl, "audit"), token, SC_OK));
        makeCallWithTokenAuthn(new URL(deploymentUrl, "admin"), token, SC_FORBIDDEN);

        // Change only groups: the same principal remains authenticated but loses userA access.
        String auditorToken = withAuthorizationClaims(token, "[\"auditor\"]");
        Properties auditor = identity(deploymentUrl, auditorToken);
        assertEquals(PRINCIPAL, auditor.getProperty("principal"));
        assertEquals("false", auditor.getProperty("userA"));
        assertEquals("true", auditor.getProperty("auditor"));
        assertEquals("false", auditor.getProperty("admin"));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(new URL(deploymentUrl, "audit"), auditorToken, SC_OK));
        makeCallWithTokenAuthn(new URL(deploymentUrl, "user"), auditorToken, SC_FORBIDDEN);
    }

    private static Properties identity(URL deploymentUrl, String token) throws Exception {
        Properties identity = new Properties();
        identity.load(new StringReader(makeCallWithTokenAuthn(new URL(deploymentUrl, "identity"), token, SC_OK)));
        return identity;
    }

    /** Uses the configured sub claim as the principal even when username differs or is absent. */
    @Test
    @OperateOnDeployment(CUSTOM_PRINCIPAL_REALM)
    public void testCustomPrincipal(@ArquillianResource URL deploymentUrl) throws Exception {
        // Distinct username and sub values prove that the configured claim supplies the principal.
        assertEquals(CUSTOM_PRINCIPAL, makeCallWithTokenAuthn(principalUrl(deploymentUrl),
                withPrincipalClaims(createSignedJwt(), PRINCIPAL, CUSTOM_PRINCIPAL), SC_OK));
        assertEquals(CUSTOM_PRINCIPAL, makeCallWithTokenAuthn(principalUrl(deploymentUrl),
                withPrincipalClaims(createSignedJwt(), null, CUSTOM_PRINCIPAL), SC_OK));
    }

    /** Rejects a token missing the default username principal claim after a successful control. */
    @Test
    @OperateOnDeployment(NAME)
    public void testMissingPrincipal(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = withPrincipalClaims(createSignedJwt(), PRINCIPAL, CUSTOM_PRINCIPAL);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        // A valid sub must not substitute for the missing default username claim.
        // The installed realm throws during principal mapping, producing HTTP 500.
        makeCallWithTokenAuthn(principalUrl, withPrincipalClaims(token, null, CUSTOM_PRINCIPAL), SC_INTERNAL_SERVER_ERROR);
    }

    /** Rejects a token missing the selected sub principal claim even when username is present. */
    @Test
    @OperateOnDeployment(CUSTOM_PRINCIPAL_REALM)
    public void testMissingCustomPrincipal(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = withPrincipalClaims(createSignedJwt(), PRINCIPAL, CUSTOM_PRINCIPAL);
        assertEquals(CUSTOM_PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        // A valid username must not substitute for the missing configured sub claim.
        // The installed realm throws during principal mapping, producing HTTP 500.
        makeCallWithTokenAuthn(principalUrl, withPrincipalClaims(token, PRINCIPAL, null), SC_INTERNAL_SERVER_ERROR);
    }

    /** Accepts an RS384 signature using the configured RSA verification key. */
    @Test
    @OperateOnDeployment(NAME)
    public void testRs384Signature(@ArquillianResource URL deploymentUrl) throws Exception {
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl(deploymentUrl),
                createSignedJwt(signingKeys.getPrivate(), null, "RS384"), SC_OK));
    }

    /** Accepts an RS512 signature using the configured RSA verification key. */
    @Test
    @OperateOnDeployment(NAME)
    public void testRs512Signature(@ArquillianResource URL deploymentUrl) throws Exception {
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl(deploymentUrl),
                createSignedJwt(signingKeys.getPrivate(), null, "RS512"), SC_OK));
    }

    /** Rejects PS256 while the same key and claims authenticate under supported RS256. */
    @Test
    @OperateOnDeployment(NAME)
    public void testUnsupportedSignatureAlgorithm(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        // Preserve the key and exact claims, but use a correctly signed, unsupported PS256 token.
        String signingInput = encodedHeader(null, "PS256") + "." + token.split("\\.")[1];
        makeCallWithTokenAuthn(principalUrl, signJwt(signingInput, signingKeys.getPrivate(), "PS256"), SC_UNAUTHORIZED);
    }

    /** Accepts each issuer listed in the management-configured realm. */
    @Test
    @OperateOnDeployment(NAME)
    public void testConfiguredIssuers(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, withIssuer(token, SECOND_ISSUER), SC_OK));
    }

    /** Rejects an unlisted issuer while retaining the accepted token's other claims and signing key. */
    @Test
    @OperateOnDeployment(NAME)
    public void testWrongIssuer(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        makeCallWithTokenAuthn(principalUrl, withIssuer(token, "unlisted-issuer.wildfly.org"), SC_UNAUTHORIZED);
    }

    /** Rejects omission of the required issuer after authenticating an otherwise identical token. */
    @Test
    @OperateOnDeployment(NAME)
    public void testMissingIssuer(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        makeCallWithTokenAuthn(principalUrl, withIssuer(token, null), SC_UNAUTHORIZED);
    }

    /** Accepts a matching audience encoded as a single string. */
    @Test
    @OperateOnDeployment(NAME)
    public void testAudienceString(@ArquillianResource URL deploymentUrl) throws Exception {
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl(deploymentUrl), createSignedJwt(), SC_OK));
    }

    /** Accepts a matching audience in an array even when preceded by a nonmatching audience. */
    @Test
    @OperateOnDeployment(NAME)
    public void testAudienceArray(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                withAudience(token, "[\"other-application\",\"" + AUDIENCE + "\"]"), SC_OK));
    }

    /** Rejects omission of the required audience after a successful authentication control. */
    @Test
    @OperateOnDeployment(NAME)
    public void testMissingAudience(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        makeCallWithTokenAuthn(principalUrl, withAudience(token, null), SC_UNAUTHORIZED);
    }

    /** Rejects empty string and empty array audiences after a successful authentication control. */
    @Test
    @OperateOnDeployment(NAME)
    public void testEmptyAudience(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        makeCallWithTokenAuthn(principalUrl, withAudience(token, "\"\""), SC_UNAUTHORIZED);
        makeCallWithTokenAuthn(principalUrl, withAudience(token, "[]"), SC_UNAUTHORIZED);
    }

    /** Rejects nonmatching string and array audiences without changing the signing key or other claims. */
    @Test
    @OperateOnDeployment(NAME)
    public void testWrongAudience(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        makeCallWithTokenAuthn(principalUrl, withAudience(token, "\"other-application\""), SC_UNAUTHORIZED);
        makeCallWithTokenAuthn(principalUrl,
                withAudience(token, "[\"other-application\",\"another-application\"]"), SC_UNAUTHORIZED);
    }

    /** Accepts a token whose expiry and not-before times include the current instant. */
    @Test
    @OperateOnDeployment(NAME)
    public void testValidLifetime(@ArquillianResource URL deploymentUrl) throws Exception {
        long now = Instant.now().getEpochSecond();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl(deploymentUrl),
                createJwtWithTimeClaims(now + 3600, now - 3600), SC_OK));
    }

    /** Rejects a past expiry while preserving the successfully authenticated token's other claims. */
    @Test
    @OperateOnDeployment(NAME)
    public void testExpiredToken(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        long now = Instant.now().getEpochSecond();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                createJwtWithTimeClaims(now + 3600, now - 3600), SC_OK));

        // Change only exp, keeping nbf earlier than the expired token's expiry.
        makeCallWithTokenAuthn(principalUrl, createJwtWithTimeClaims(now - 1800, now - 3600), SC_UNAUTHORIZED);
    }

    /** Rejects a future not-before time while preserving the successfully authenticated token's other claims. */
    @Test
    @OperateOnDeployment(NAME)
    public void testFutureNotBefore(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        long now = Instant.now().getEpochSecond();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                createJwtWithTimeClaims(now + 3600, now - 3600), SC_OK));

        // Change only nbf, keeping it earlier than the unchanged future expiry.
        makeCallWithTokenAuthn(principalUrl, createJwtWithTimeClaims(now + 3600, now + 1800), SC_UNAUTHORIZED);
    }

    /** Accepts omission of exp, nbf or both because neither time claim is mandatory. */
    @Test
    @OperateOnDeployment(NAME)
    public void testAbsentTimeClaims(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        long now = Instant.now().getEpochSecond();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                createJwtWithTimeClaims(now + 3600, now - 3600), SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                createJwtWithTimeClaims(null, now - 3600), SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                createJwtWithTimeClaims(now + 3600, null), SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, createJwtWithTimeClaims(null, null), SC_OK));
    }

    /** Rejects a signature made with a different private key after verifying the configured signer. */
    @Test
    @OperateOnDeployment(NAME)
    public void testWrongSigningKey(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String signingInput = token.substring(0, token.lastIndexOf('.'));
        String wrongKeyToken = signJwt(signingInput, generator.generateKeyPair().getPrivate());
        makeCallWithTokenAuthn(principalUrl, wrongKeyToken, SC_UNAUTHORIZED);
    }

    /** Rejects a changed principal payload when the original signature is retained. */
    @Test
    @OperateOnDeployment(NAME)
    public void testTamperedPayload(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        String[] parts = token.split("\\.");
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        String tamperedClaims = claims.replace(PRINCIPAL, "tampered-user@wildfly.org");
        // Keep the original signature while changing only the principal in an otherwise valid payload.
        String tamperedToken = parts[0] + "." + BASE64_URL.encodeToString(tamperedClaims.getBytes(StandardCharsets.UTF_8))
                + "." + parts[2];
        makeCallWithTokenAuthn(principalUrl, tamperedToken, SC_UNAUTHORIZED);
    }

    /** Rejects an unsigned token when the realm has a signature verification key. */
    @Test
    @OperateOnDeployment(NAME)
    public void testUnsignedTokenRejected(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt();
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        String[] parts = token.split("\\.");
        String unsignedHeader = BASE64_URL.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String unsignedToken = unsignedHeader + "." + parts[1] + ".";
        makeCallWithTokenAuthn(principalUrl, unsignedToken, SC_UNAUTHORIZED);
    }

    /** Verifies a token using the public key from the configured certificate alias. */
    @Test
    @OperateOnDeployment(CERTIFICATE_REALM)
    public void testKeyStoreCertificate(@ArquillianResource URL deploymentUrl) throws Exception {
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl(deploymentUrl),
                createSignedJwt(certificateSigningKey), SC_OK));
    }

    /** Rejects another certificate's signer even when that certificate is present in the same store. */
    @Test
    @OperateOnDeployment(CERTIFICATE_REALM)
    public void testKeyStoreWrongSigningKey(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt(certificateSigningKey);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        // The other certificate is present in the same store, but is not the configured alias.
        String signingInput = token.substring(0, token.lastIndexOf('.'));
        makeCallWithTokenAuthn(principalUrl, signJwt(signingInput, otherCertificateSigningKey), SC_UNAUTHORIZED);
    }

    /** Selects each configured local verification key by its token kid. */
    @Test
    @OperateOnDeployment(KEY_MAP_REALM)
    public void testLocalKeyMap(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                createSignedJwt(firstLocalSigningKeys.getPrivate(), FIRST_KEY_ID), SC_OK));
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl,
                createSignedJwt(secondLocalSigningKeys.getPrivate(), SECOND_KEY_ID), SC_OK));
    }

    /** Rejects an unknown kid even when the token is signed by a configured local key. */
    @Test
    @OperateOnDeployment(KEY_MAP_REALM)
    public void testUnknownLocalKeyId(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt(firstLocalSigningKeys.getPrivate(), FIRST_KEY_ID);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        // Keep the claims and signer, and sign the changed header so that only key selection fails.
        String signingInput = encodedHeader("unknown-signer") + "." + token.split("\\.")[1];
        makeCallWithTokenAuthn(principalUrl, signJwt(signingInput, firstLocalSigningKeys.getPrivate()), SC_UNAUTHORIZED);
    }

    /** Rejects a token signed by another configured map key instead of the key selected by kid. */
    @Test
    @OperateOnDeployment(KEY_MAP_REALM)
    public void testLocalKeyMismatch(@ArquillianResource URL deploymentUrl) throws Exception {
        URL principalUrl = principalUrl(deploymentUrl);
        String token = createSignedJwt(firstLocalSigningKeys.getPrivate(), FIRST_KEY_ID);
        assertEquals(PRINCIPAL, makeCallWithTokenAuthn(principalUrl, token, SC_OK));

        // Keep the selected kid and claims, but sign with the other configured key.
        String signingInput = token.substring(0, token.lastIndexOf('.'));
        makeCallWithTokenAuthn(principalUrl, signJwt(signingInput, secondLocalSigningKeys.getPrivate()), SC_UNAUTHORIZED);
    }

    private static String createSignedJwt() throws Exception {
        return createSignedJwt(signingKeys.getPrivate());
    }

    private static String createSignedJwt(PrivateKey privateKey) throws Exception {
        return createSignedJwt(privateKey, null);
    }

    private static String createSignedJwt(PrivateKey privateKey, String keyId) throws Exception {
        return createSignedJwt(privateKey, keyId, "RS256");
    }

    private static String createSignedJwt(PrivateKey privateKey, String keyId, String algorithm) throws Exception {
        return createSignedJwt(privateKey, keyId, algorithm, Instant.now().getEpochSecond() + 3600, null);
    }

    private static String createJwtWithTimeClaims(Long expiresAt, Long notBefore) throws Exception {
        return createSignedJwt(signingKeys.getPrivate(), null, "RS256", expiresAt, notBefore);
    }

    private static String createSignedJwt(PrivateKey privateKey, String keyId, String algorithm,
            Long expiresAt, Long notBefore) throws Exception {
        String claims = "{\"username\":\"" + PRINCIPAL + "\",\"iss\":\"" + ISSUER + "\",\"aud\":\"" + AUDIENCE
                + "\"" + (expiresAt == null ? "" : ",\"exp\":" + expiresAt)
                + (notBefore == null ? "" : ",\"nbf\":" + notBefore) + ",\"groups\":[\"userA\"]}";
        String signingInput = encodedHeader(keyId, algorithm) + "."
                + BASE64_URL.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
        return signJwt(signingInput, privateKey, algorithm);
    }

    private static String withIssuer(String token, String issuer) throws Exception {
        String[] parts = token.split("\\.");
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        // Replace only the issuer in the generated payload, preserving every other claim and the header.
        String updatedClaims = claims.replace("\"iss\":\"" + ISSUER + "\",",
                issuer == null ? "" : "\"iss\":\"" + issuer + "\",");
        String signingInput = parts[0] + "." + BASE64_URL.encodeToString(updatedClaims.getBytes(StandardCharsets.UTF_8));
        return signJwt(signingInput, signingKeys.getPrivate());
    }

    private static String withPrincipalClaims(String token, String username, String subject) throws Exception {
        String[] parts = token.split("\\.");
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        // The test payload places username first; replace only principal claims and sign again.
        String updatedClaims = claims.replaceFirst("^\\{(?:\"username\":\"[^\"]*\",)?(?:\"sub\":\"[^\"]*\",)?", "{");
        updatedClaims = "{" + (username == null ? "" : "\"username\":\"" + username + "\",")
                + (subject == null ? "" : "\"sub\":\"" + subject + "\",") + updatedClaims.substring(1);
        return signJwt(parts[0] + "." + BASE64_URL.encodeToString(updatedClaims.getBytes(StandardCharsets.UTF_8)),
                signingKeys.getPrivate());
    }

    private static String withAudience(String token, String audienceJson) throws Exception {
        String[] parts = token.split("\\.");
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        // Replace only the audience in the generated payload, preserving every other claim and the header.
        String updatedClaims = claims.replace("\"aud\":\"" + AUDIENCE + "\",",
                audienceJson == null ? "" : "\"aud\":" + audienceJson + ",");
        String signingInput = parts[0] + "." + BASE64_URL.encodeToString(updatedClaims.getBytes(StandardCharsets.UTF_8));
        return signJwt(signingInput, signingKeys.getPrivate());
    }

    private static String withAuthorizationClaims(String token, String groupsJson) throws Exception {
        String[] parts = token.split("\\.");
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        String updatedClaims = claims.replaceFirst("\"groups\":\\[[^]]*\\]", "\"groups\":" + groupsJson);
        if (!updatedClaims.contains("\"department\"")) {
            updatedClaims = updatedClaims.substring(0, updatedClaims.length() - 1)
                    + ",\"department\":\"engineering\",\"projects\":[\"alpha\",\"beta\"]}";
        }
        return signJwt(parts[0] + "." + BASE64_URL.encodeToString(updatedClaims.getBytes(StandardCharsets.UTF_8)),
                signingKeys.getPrivate());
    }

    /**
     * Configures generated PEM, certificate-alias and local-map JWT realms, plus sub-principal and group-based
     * authorization.
     */
    static class ServerSetupTask extends AbstractElytronSetupTask {

        private Path directory;

        @Override
        protected void setup(ModelControllerClient client) throws Exception {
            try {
                KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                generator.initialize(2048);
                signingKeys = generator.generateKeyPair();
                firstLocalSigningKeys = generator.generateKeyPair();
                secondLocalSigningKeys = generator.generateKeyPair();
                directory = Files.createTempDirectory(Path.of("target"), NAME + "-").toAbsolutePath();
                createKeyStore();
                super.setup(client);
            } catch (Exception | Error e) {
                try {
                    cleanupKeys();
                } catch (Exception cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                }
                throw e;
            }
        }

        private void createKeyStore() throws Exception {
            SelfSignedX509CertificateAndSigningKey signer = certificate("JWT signer");
            SelfSignedX509CertificateAndSigningKey otherSigner = certificate("Other JWT signer");
            certificateSigningKey = signer.getSigningKey();
            otherCertificateSigningKey = otherSigner.getSigningKey();

            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setCertificateEntry(CERTIFICATE_ALIAS, signer.getSelfSignedCertificate());
            store.setCertificateEntry("other-signer", otherSigner.getSelfSignedCertificate());
            try (var out = Files.newOutputStream(directory.resolve("signers.p12"))) {
                store.store(out, STORE_PASSWORD.toCharArray());
            }
        }

        private static SelfSignedX509CertificateAndSigningKey certificate(String commonName) {
            ZonedDateTime now = ZonedDateTime.now();
            return SelfSignedX509CertificateAndSigningKey.builder()
                    .setDn(new X500Principal("CN=" + commonName))
                    .setKeyAlgorithmName("RSA").setKeySize(2048)
                    .setSignatureAlgorithmName("SHA256withRSA")
                    .setNotValidBefore(now.minusDays(1)).setNotValidAfter(now.plusDays(30))
                    .build();
        }

        @Override
        protected ConfigurableElement[] getConfigurableElements() {
            List<ConfigurableElement> elements = new ArrayList<>();
            elements.add(SimpleKeyStore.builder().withName(KEY_STORE)
                    .withPath(org.wildfly.test.security.common.elytron.Path.builder()
                            .withPath(directory.resolve("signers.p12").toString()).build())
                    .withCredentialReference(CredentialReference.builder().withClearText(STORE_PASSWORD).build())
                    .withType("PKCS12").withRequired(true).build());
            elements.add(TokenRealm.builder(NAME)
                    .withJwt(TokenRealm.jwtBuilder().withPublicKey(publicKeyPem(signingKeys.getPublic()))
                            .withIssuer(ISSUER, SECOND_ISSUER)
                            .withAudience(AUDIENCE).build())
                    .build());
            elements.add(TokenRealm.builder(CERTIFICATE_REALM)
                    .withJwt(TokenRealm.jwtBuilder().withKeyStore(KEY_STORE).withCertificate(CERTIFICATE_ALIAS)
                            .withIssuer(ISSUER).withAudience(AUDIENCE).build())
                    .build());
            elements.add(TokenRealm.builder(KEY_MAP_REALM)
                    .withJwt(TokenRealm.jwtBuilder().withKeyMap(Map.of(
                            FIRST_KEY_ID, publicKeyPem(firstLocalSigningKeys.getPublic()),
                            SECOND_KEY_ID, publicKeyPem(secondLocalSigningKeys.getPublic())))
                            .withIssuer(ISSUER).withAudience(AUDIENCE).build())
                    .build());
            elements.add(TokenRealm.builder(CUSTOM_PRINCIPAL_REALM)
                    .withPrincipalClaim("sub")
                    .withJwt(TokenRealm.jwtBuilder().withPublicKey(publicKeyPem(signingKeys.getPublic()))
                            .withIssuer(ISSUER).withAudience(AUDIENCE).build())
                    .build());
            for (String name : new String[] { NAME, CERTIFICATE_REALM, KEY_MAP_REALM, CUSTOM_PRINCIPAL_REALM }) {
                addHttpAuthentication(elements, name);
            }
            return elements.toArray(new ConfigurableElement[0]);
        }

        @Override
        protected void tearDown(ModelControllerClient client) throws Exception {
            try {
                super.tearDown(client);
            } finally {
                cleanupKeys();
            }
        }

        private void cleanupKeys() throws Exception {
            try {
                if (directory != null) {
                    Files.deleteIfExists(directory.resolve("signers.p12"));
                    Files.deleteIfExists(directory);
                    directory = null;
                }
            } finally {
                signingKeys = null;
                firstLocalSigningKeys = null;
                secondLocalSigningKeys = null;
                certificateSigningKey = null;
                otherCertificateSigningKey = null;
            }
        }
    }
}
