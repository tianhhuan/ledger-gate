package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.LinkedHashMap;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.RoutingStrategy.CACHE_AFFINITY;

final class GwStickyRouter {
    private static final int PREFIX_BYTES = 4096;

    record StickyBinding(long targetId, long providerKeyId, long expiresAtEpochMs, String upstreamModel) {}

    private final LinkedHashMap<String, StickyBinding> bindings = new LinkedHashMap<>(16, 0.75f, true);
    private final Clock clock;
    private final int capacity;

    GwStickyRouter() {
        this(Clock.systemUTC(), 20_000);
    }

    GwStickyRouter(Clock clock, int capacity) {
        this.clock = clock;
        this.capacity = capacity;
    }

    synchronized StickyBinding get(String hash) {
        if (hash == null) return null;
        var binding = bindings.get(hash);
        if (binding != null && binding.expiresAtEpochMs() <= clock.millis()) {
            bindings.remove(hash);
            return null;
        }
        return binding;
    }

    synchronized void bind(String hash, long targetId, long providerKeyId, int ttlSec) {
        bind(hash, targetId, providerKeyId, null, ttlSec);
    }

    synchronized void bind(String hash, long targetId, long providerKeyId, String upstreamModel, int ttlSec) {
        if (hash == null) return;
        bindings.put(hash, new StickyBinding(targetId, providerKeyId, clock.millis() + ttlSec * 1000L, upstreamModel));
        if (bindings.size() > capacity) bindings.pollFirstEntry();
    }

    synchronized void invalidate(String hash, StickyBinding binding) {
        if (hash != null && binding != null) bindings.remove(hash, binding);
    }

    synchronized void invalidateKey(long keyId) {
        bindings.values().removeIf(binding -> binding.providerKeyId() == keyId);
    }

    synchronized void invalidateModel(long keyId, String model) {
        bindings.values().removeIf(binding -> binding.providerKeyId() == keyId
                && model.equals(binding.upstreamModel()));
    }

    synchronized void invalidateTarget(long targetId) {
        bindings.values().removeIf(binding -> binding.targetId() == targetId);
    }

    static String fingerprint(GwExchange exchange) {
        if (exchange.route.routingStrategy() != CACHE_AFFINITY || exchange.route.stickyTtlSec() <= 0) return null;
        String header = exchange.ctx.request().getHeader("X-GW-Affinity-Key");
        if (header == null || header.isBlank()) header = exchange.ctx.request().getHeader("X-Session-Id");
        if (header == null || header.isBlank()) header = exchange.sessionId;
        return fingerprint(exchange.key.id(), exchange.model, header, exchange.body);
    }

    static String fingerprint(long keyId, String model, String header, JsonObject body) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update((keyId + ":" + model).getBytes(StandardCharsets.UTF_8));
            if (header != null && !header.isBlank()) {
                digest.update(":hdr:".getBytes(StandardCharsets.UTF_8));
                digest.update(header.getBytes(StandardCharsets.UTF_8));
            } else {
                String prefix = promptPrefix(body);
                if (prefix != null && !prefix.isEmpty()) {
                    digest.update(":msg:".getBytes(StandardCharsets.UTF_8));
                    int end = Math.min(prefix.length(), PREFIX_BYTES);
                    if (end < prefix.length() && Character.isHighSurrogate(prefix.charAt(end - 1))) end++;
                    byte[] bytes = prefix.substring(0, end).getBytes(StandardCharsets.UTF_8);
                    digest.update(bytes, 0, Math.min(bytes.length, PREFIX_BYTES));
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String promptPrefix(JsonObject body) {
        if (body == null) return null;
        String system = text(body.getValue("system"));
        if (system != null) return system;
        String instructions = text(body.getValue("instructions"));
        if (instructions != null) return instructions;
        if (body.getValue("systemInstruction") instanceof JsonObject instruction) {
            system = text(instruction.getValue("parts"));
            if (system != null) return system;
        }
        if (body.getValue("messages") instanceof JsonArray messages) {
            for (Object item : messages) {
                if (item instanceof JsonObject message && "system".equals(message.getValue("role"))) {
                    system = text(message.getValue("content"));
                    if (system != null) return system;
                }
            }
            if (!messages.isEmpty() && messages.getValue(0) instanceof JsonObject message)
                return text(message.getValue("content"));
        }
        Object input = body.getValue("input");
        String inputText = text(input);
        if (inputText != null) return inputText;
        if (input instanceof JsonArray items && !items.isEmpty() && items.getValue(0) instanceof JsonObject item) {
            return text(item.getValue("content"));
        }
        if (body.getValue("contents") instanceof JsonArray contents && !contents.isEmpty()
                && contents.getValue(0) instanceof JsonObject content) return text(content.getValue("parts"));
        return null;
    }

    private static String text(Object value) {
        if (value instanceof String string) return string.isEmpty() ? null : string;
        if (value instanceof JsonArray parts) {
            var prefix = new StringBuilder();
            for (Object part : parts) {
                if (part instanceof JsonObject object && object.getValue("text") instanceof String string) {
                    int count = Math.min(string.length(), PREFIX_BYTES + 1 - prefix.length());
                    prefix.append(string, 0, count);
                    if (prefix.length() > PREFIX_BYTES) break;
                }
            }
            if (!prefix.isEmpty()) return prefix.toString();
        }
        return null;
    }
}
