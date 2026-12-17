/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.jboss.as.test.shared;

import static org.assertj.core.api.Assertions.*;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.controller.client.helpers.Operations;
import org.jboss.as.controller.descriptions.ModelDescriptionConstants;
import org.jboss.as.server.suspend.SuspensionStateProvider;
import org.jboss.dmr.ModelNode;

/**
 * Enumerates server operations.
 * @author Paul Ferraro
 */
public enum ServerOperation {
    /** Initiates server suspension, returning immediately */
    SUSPEND_NO_WAIT(ModelDescriptionConstants.SUSPEND),
    /** Initiates server suspension, waiting until completion (or timeout) */
    SUSPEND(ModelDescriptionConstants.SUSPEND, Map.of(ModelDescriptionConstants.SUSPEND_TIMEOUT, new ModelNode(TimeoutUtil.adjust(Duration.ofSeconds(60)).toSeconds()))) {
        @Override
        public ModelNode execute(ManagementClient client) throws IOException {
            ModelNode result = super.execute(client);
            // If server suspension times out, the operation still returns successfully (for compatibility reasons)
            assertThat(Optional.ofNullable(READ_SUSPEND_STATE.execute(client).asStringOrNull()).map(SuspensionStateProvider.State::valueOf).orElse(null)).isSameAs(SuspensionStateProvider.State.SUSPENDED);
            return result;
        }
    },
    /**
     * Resumes the server, returning once complete.
     */
    RESUME(ModelDescriptionConstants.RESUME),
    /** Returns the suspension state of the server */
    READ_SUSPEND_STATE(ModelDescriptionConstants.READ_ATTRIBUTE_OPERATION, Map.of(ModelDescriptionConstants.NAME, new ModelNode(ModelDescriptionConstants.SUSPEND_STATE)))
    ;

    private final String name;
    private final Map<String, ModelNode> parameters;

    ServerOperation(String operationName) {
        this(operationName, Map.of());
    }

    ServerOperation(String name, Map<String, ModelNode> parameters) {
        this.name = name;
        this.parameters = parameters;
    }

    public ModelNode execute(ManagementClient client) throws IOException {
        ModelNode operation = Operations.createOperation(this.name);
        for (Map.Entry<String, ModelNode> entry : this.parameters.entrySet()) {
            operation.get(entry.getKey()).set(entry.getValue());
        }
        ModelNode result = client.getControllerClient().execute(operation);
        assertThat(result.get(ModelDescriptionConstants.OUTCOME).asStringOrNull()).as(() -> result.toJSONString(false)).isEqualTo(ModelDescriptionConstants.SUCCESS);
        return result.get(ModelDescriptionConstants.RESULT);
    }

    public static void await(ManagementClient client, SuspensionStateProvider.State state, Duration timeout) throws IOException {
        Instant deadline = Instant.now().plus(timeout);
        ModelNode result = ServerOperation.READ_SUSPEND_STATE.execute(client);
        SuspensionStateProvider.State currentState = Optional.ofNullable(result.asStringOrNull()).map(SuspensionStateProvider.State::valueOf).orElse(null);
        while ((currentState != state) && Instant.now().isBefore(deadline)) {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            result = ServerOperation.READ_SUSPEND_STATE.execute(client);
            currentState = Optional.ofNullable(result.asStringOrNull()).map(SuspensionStateProvider.State::valueOf).orElse(null);
        }
        assertThat(currentState).isSameAs(state);
    }
}
