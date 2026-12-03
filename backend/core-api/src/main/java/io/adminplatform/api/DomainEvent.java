package io.adminplatform.api;

import io.vertx.core.json.JsonObject;

public record DomainEvent(String id, String type, String occurredAt, JsonObject data) {
    public DomainEvent {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}") || type == null || type.length() > 64
                || !type.matches("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+")) {
            throw new IllegalArgumentException("Invalid monitor event ID or type");
        }
        data = data.copy();
    }

    @Override public JsonObject data() { return data.copy(); }

    public JsonObject json() {
        return new JsonObject().put("id", id).put("type", type).put("occurredAt", occurredAt).put("data", data());
    }
}
