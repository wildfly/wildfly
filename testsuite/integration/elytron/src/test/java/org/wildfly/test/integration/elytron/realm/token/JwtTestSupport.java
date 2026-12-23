/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.Base64;

/**
 * JWT encoding, signing and RSA JWK serialization without implicit claim defaults.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
final class JwtTestSupport {

    static final String ISSUER = "issuer.wildfly.org";
    static final String AUDIENCE = "signed-jwt-application";
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();

    private JwtTestSupport() {
    }

    static String encode(String json) {
        return BASE64_URL.encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    static String encodedHeader(String keyId) {
        return encodedHeader(keyId, "RS256");
    }

    static String encodedHeader(String keyId, String algorithm) {
        return encode(header(keyId, null, algorithm));
    }

    static String header(String keyId, String jku, String algorithm) {
        return "{\"alg\":\"" + algorithm + "\",\"typ\":\"JWT\""
                + (keyId == null ? "" : ",\"kid\":\"" + keyId + "\"")
                + (jku == null ? "" : ",\"jku\":\"" + jku + "\"") + "}";
    }

    // Raw JSON is intentional: callers must retain omitted claims and deliberately invalid forms.
    static String signed(String header, String claims, PrivateKey key, String algorithm) throws Exception {
        return signJwt(encode(header) + "." + encode(claims), key, algorithm);
    }

    static String unsigned(String claims) {
        return encode(header(null, null, "none")) + "." + encode(claims) + ".";
    }

    static String jwk(String id, KeyPair keys) {
        RSAPublicKey key = (RSAPublicKey) keys.getPublic();
        return "{\"kty\":\"RSA\",\"kid\":\"" + id + "\",\"n\":\"" + unsignedInteger(key.getModulus())
                + "\",\"e\":\"" + unsignedInteger(key.getPublicExponent()) + "\"}";
    }

    private static String unsignedInteger(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return BASE64_URL.encodeToString(bytes[0] == 0 ? java.util.Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    static String publicKeyPem(PublicKey publicKey) {
        return "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[] { '\n' }).encodeToString(publicKey.getEncoded())
                + "\n-----END PUBLIC KEY-----";
    }

    static String signJwt(String signingInput, PrivateKey privateKey) throws Exception {
        return signJwt(signingInput, privateKey, "RS256");
    }

    static String signJwt(String signingInput, PrivateKey privateKey, String algorithm) throws Exception {
        String signatureAlgorithm = switch (algorithm) {
            case "RS256" -> "SHA256withRSA";
            case "RS384" -> "SHA384withRSA";
            case "RS512" -> "SHA512withRSA";
            case "PS256" -> "RSASSA-PSS";
            default -> throw new IllegalArgumentException("Unsupported test signing algorithm: " + algorithm);
        };
        Signature signature = Signature.getInstance(signatureAlgorithm);
        if ("PS256".equals(algorithm)) {
            signature.setParameter(new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1));
        }
        signature.initSign(privateKey);
        signature.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + BASE64_URL.encodeToString(signature.sign());
    }
}
