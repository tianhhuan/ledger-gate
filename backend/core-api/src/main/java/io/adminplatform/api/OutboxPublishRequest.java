package io.adminplatform.api;

import io.vertx.core.json.JsonObject;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable request to append an event to the transactional outbox inside a business transaction.
 *
 * @param topic       printable ASCII topic name (1 to 64 characters)
 * @param bizKey      printable ASCII business idempotency key within the topic (1 to 128 characters)
 * @param payload     JSON payload (defensively copied)
 * @param availableAt earliest delivery timestamp in UTC, or {@code null} for immediate delivery using the
 *                    database's {@code UTC_TIMESTAMP(3)}
 * @param maxRetries  maximum total delivery attempts (including the first attempt); must be {@code >= 1}
 * @param traceId     optional printable ASCII trace identifier (at most 64 characters)
 */
public record OutboxPublishRequest(String topic, String bizKey, JsonObject payload, Instant availableAt,
                                   int maxRetries, String traceId) {
    public static final int DEFAULT_MAX_RETRIES = 8;

    public OutboxPublishRequest {
        if (topic == null || topic.isBlank() || topic.length() > 64 || !isPrintableAscii(topic)) {
            throw new IllegalArgumentException("topic must contain 1 to 64 printable ASCII characters");
        }
        if (bizKey == null || bizKey.isBlank() || bizKey.length() > 128 || !isPrintableAscii(bizKey)) {
            throw new IllegalArgumentException("bizKey must contain 1 to 128 printable ASCII characters");
        }
        payload = Objects.requireNonNull(payload, "payload").copy();
        if (maxRetries < 1) {
            throw new IllegalArgumentException("maxRetries must be at least 1");
        }
        if (traceId != null && (traceId.length() > 64 || !isPrintableAscii(traceId))) {
            throw new IllegalArgumentException("traceId must contain at most 64 printable ASCII characters");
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
        return new OutboxPublishRequest(topic, bizKey, payload, null, maxRetries, traceId);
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

    private static boolean isPrintableAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }
}
