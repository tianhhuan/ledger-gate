package io.adminplatform.api;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Validated write fields. A present null and an omitted field have different meanings for PATCH. */
public record WriteCommand(Map<String, Object> fields) {
    public WriteCommand {
        var snapshot = new LinkedHashMap<String, Object>();
        fields.forEach((key, value) -> snapshot.put(key, immutable(value)));
        fields = Collections.unmodifiableMap(snapshot);
    }

    public static WriteCommand from(JsonObject payload) { return new WriteCommand(payload.getMap()); }
    public String text(String field) { return (String) fields.get(field); }
    public boolean flag(String field) { return (Boolean) fields.get(field); }

    public List<String> ids(String field) {
        return ((List<?>) fields.get(field)).stream().map(String.class::cast).toList();
    }

    public JsonObject json() { return new JsonObject(new LinkedHashMap<>(fields)).copy(); }

    private static Object immutable(Object value) {
        if (value instanceof JsonArray array) return array.stream().map(WriteCommand::immutable).toList();
        if (value instanceof List<?> list) return list.stream().map(WriteCommand::immutable).toList();
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof Integer
                || value instanceof Long || value instanceof Double) return value;
        throw new IllegalArgumentException("Unsupported write field type");
    }
}
