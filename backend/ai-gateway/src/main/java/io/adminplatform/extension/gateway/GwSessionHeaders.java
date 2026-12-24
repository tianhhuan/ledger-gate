package io.adminplatform.extension.gateway;

import io.vertx.core.MultiMap;
import io.vertx.core.json.JsonObject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Extracts a client session identifier from chat request headers and substitutes
 * {@code {session.id}} (optional) or {@code {session.id!}} (required) placeholders
 * in provider default headers.
 */
final class GwSessionHeaders {
    static final String OPTIONAL = "{session.id}";
    static final String REQUIRED = "{session.id!}";
    private static final List<String> SOURCES = List.of(
            "X-Session-Id",
            "X-Session-Affinity",
            "session-id",
            "session_id",
            "X-OpenCode-Session-Id");

    private GwSessionHeaders() {}

    static String extract(MultiMap headers) {
        for (String name : SOURCES) {
            String value = headers.get(name);
            if (value == null || value.isBlank()) continue;
            String id = value.strip();
            if (id.length() <= 512 && id.chars().allMatch(c -> c > 32 && c < 127)) return id;
        }
        return null;
    }

    static boolean dynamic(String value) {
        return OPTIONAL.equals(value) || REQUIRED.equals(value);
    }

    // Model discovery and connectivity checks use /models, not a chat session.
    static void applyStatic(JsonObject defaults, MultiMap headers) {
        defaults.forEach(entry -> {
            String value = (String) entry.getValue();
            if (!dynamic(value)) headers.set(entry.getKey(), value);
        });
    }

    static Map<String, String> resolve(Map<String, String> defaults, String id) {
        if (!defaults.containsValue(OPTIONAL) && !defaults.containsValue(REQUIRED)) return defaults;
        var resolved = new HashMap<String, String>();
        defaults.forEach((name, value) -> {
            if (!dynamic(value)) resolved.put(name, value);
            else if (id != null) resolved.put(name, id);
        });
        return Map.copyOf(resolved);
    }
}
