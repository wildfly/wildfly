/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.test.integration.elytron.realm.token;

import static org.junit.Assert.assertEquals;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared introspection request contract and explicit positive-response data.
 *
 * @author <a href="mailto:darran.lofthouse@jboss.com">Darran Lofthouse</a>
 */
final class IntrospectionTestSupport {
    static final String CLIENT_ID = "introspection-client";
    static final String CLIENT_SECRET = "introspection-test-secret";
    static final String PRINCIPAL = "introspected-user@wildfly.org";
    static final String TOKEN = "opaque-access-token";
    static final String CLAIMS = "\"username\":\"" + PRINCIPAL + "\",\"groups\":[\"userA\"]";
    static final String ACTIVE_RESPONSE = "{\"active\":true," + CLAIMS + "}";

    private IntrospectionTestSupport() {
    }

    static void assertRequest(TokenEndpoint endpoint, String token, int count) {
        assertEquals("Each bearer authentication must contact the introspection endpoint once", count, endpoint.requestCount());
        TokenEndpoint.Request request = endpoint.recordedRequests().get(count - 1);
        assertEquals("POST", request.method());
        assertEquals("/introspect", request.path());
        assertEquals("Basic " + Base64.getEncoder().encodeToString(
                (CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8)), request.authorization());
        assertEquals("application/x-www-form-urlencoded", request.contentType());

        Map<String, List<String>> parameters = new HashMap<>();
        for (String parameter : request.body().split("&")) {
            String[] pair = parameter.split("=", 2);
            assertEquals("Each form parameter must have a value", 2, pair.length);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            String value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            parameters.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
        }
        assertEquals(Map.of("token", List.of(token), "token_type_hint", List.of("access_token")), parameters);
    }
}
