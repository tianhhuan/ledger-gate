package io.adminplatform.api;

import io.vertx.core.json.JsonObject;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable transactional outbox event claimed for delivery.
 */
public record OutboxEvent(long id, String topic, String bizKey, JsonObject payload, int retryCount, int maxRetries,
                          Instant availableAt, String traceId, Instant createdAt) {
    public OutboxEvent {
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(bizKey, "bizKey");
        payload = Objects.requireNonNull(payload, "payload").copy();
        Objects.requireNonNull(availableAt, "availableAt");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}
