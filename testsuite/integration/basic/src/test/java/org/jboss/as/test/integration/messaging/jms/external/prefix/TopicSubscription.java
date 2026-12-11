/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.jboss.as.test.integration.messaging.jms.external.prefix;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.awaitility.Awaitility;
import org.jboss.as.arquillian.container.ManagementClient;
import org.jboss.as.controller.client.helpers.Operations;
import org.jboss.as.test.integration.common.HttpRequest;
import org.jboss.as.test.integration.common.jms.JMSOperations;
import org.jboss.as.test.shared.TimeoutUtil;
import org.jboss.dmr.ModelNode;

/**
 * Helps the external destination tests wait for asynchronous topic MDB subscription setup.
 * For an embedded broker, it finds a multicast runtime queue with an active consumer on the
 * expected address. For a remote broker, where those runtime queues are not exposed through
 * the local management model, it retries the topic round trip until the subscriber replies.
 */
final class TopicSubscription {
    private TopicSubscription() {
    }

    static void awaitConsumer(ManagementClient client, JMSOperations ops, String topicAddress) {
        Awaitility.await("A consumer for topic " + topicAddress)
                .atMost(TimeoutUtil.adjust(Duration.ofSeconds(30)))
                .until(() -> findConsumerQueue(client, ops, topicAddress) != null);
    }

    static String findConsumerQueue(ManagementClient client, JMSOperations ops, String topicAddress) throws IOException {
        ModelNode list = Operations.createOperation("read-children-names", ops.getServerAddress());
        list.get("child-type").set("runtime-queue");
        ModelNode queues = Operations.readResult(client.getControllerClient().execute(list));
        if (queues.isDefined()) {
            for (ModelNode queue : queues.asList()) {
                String name = queue.asString();
                ModelNode read = Operations.createReadResourceOperation(ops.getServerAddress().add("runtime-queue", name), false);
                read.get("include-runtime").set(true);
                ModelNode response = client.getControllerClient().execute(read);
                // Temporary queues can disappear between listing and reading them.
                if (Operations.isSuccessfulOutcome(response)) {
                    ModelNode result = Operations.readResult(response);
                    if (topicAddress.equals(result.get("queue-address").asString())
                            && "MULTICAST".equals(result.get("routing-type").asString())
                            && result.get("consumer-count").asInt() > 0) {
                        return name;
                    }
                }
            }
        }
        return null;
    }

    static void awaitRemoteReply(String url, String expectedReply) {
        // A remote broker has no runtime-queue resources in this server's management model.
        // A successful round trip proves that the non-durable subscription is active.
        Awaitility.await("A reply from the remote topic subscriber")
                .atMost(TimeoutUtil.adjust(Duration.ofSeconds(30)))
                .until(() -> expectedReply.equals(HttpRequest.get(url, TimeoutUtil.adjust(Duration.ofSeconds(10)).toMillis(), TimeUnit.MILLISECONDS)));
    }
}
