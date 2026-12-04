package io.adminplatform.api;

import io.vertx.core.json.JsonObject;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable request to append an event to the transactional outbox inside a business transaction.
 */
public record OutboxPublishRequest(String topic, String bizKey, JsonObject payload, Instant availableAt,
                                   int maxRetries, String traceId) {
    public static final int DEFAULT_MAX_RETRIES = 8;

    public OutboxPublishRequest {
        if (topic == null || topic.isBlank() || topic.length() > 64) {
            throw new IllegalArgumentException("topic must contain 1 to 64 characters");
        }
        if (bizKey == null || bizKey.isBlank() || bizKey.length() > 128) {
            throw new IllegalArgumentException("bizKey must contain 1 to 128 characters");
        }
        payload = Objects.requireNonNull(payload, "payload").copy();
        Objects.requireNonNull(availableAt, "availableAt");
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be non-negative");
        }
        if (traceId != null && traceId.length() > 64) {
            throw new IllegalArgumentException("traceId exceeds 64 characters");
        }
    }

    public static OutboxPublishRequest immediate(String topic, String bizKey, JsonObject payload) {
        return immediate(topic, bizKey, payload, DEFAULT_MAX_RETRIES, null);
    }

    public static OutboxPublishRequest immediate(String topic, String bizKey, JsonObject payload, String traceId) {
        return immediate(topic, bizKey, payload, DEFAULT_MAX_RETRIES, traceId);
    }

    public static OutboxPublishRequest immediate(String topic, String bizKey, JsonObject payload,
                                                 int maxRetries, String traceId) {
        return new OutboxPublishRequest(topic, bizKey, payload, Instant.now(), maxRetries, traceId);
    }

    public static OutboxPublishRequest delayed(String topic, String bizKey, JsonObject payload, Duration delay) {
        return delayed(topic, bizKey, payload, delay, DEFAULT_MAX_RETRIES, null);
    }

    public static OutboxPublishRequest delayed(String topic, String bizKey, JsonObject payload,
                                               Duration delay, String traceId) {
        return delayed(topic, bizKey, payload, delay, DEFAULT_MAX_RETRIES, traceId);
    }

    public static OutboxPublishRequest delayed(String topic, String bizKey, JsonObject payload,
                                               Duration delay, int maxRetries, String traceId) {
        Objects.requireNonNull(delay, "delay");
        if (delay.isNegative()) {
            throw new IllegalArgumentException("delay must not be negative");
        }
        return new OutboxPublishRequest(topic, bizKey, payload, Instant.now().plus(delay), maxRetries, traceId);
    }
}
