package io.adminplatform.runtime;

import io.adminplatform.api.DomainEvent;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import java.util.UUID;

public final class Events {
    public static final String ADDRESS = "admin.platform.events";
    public static final String AUDIT = "admin.platform.audit";
    private final Vertx vertx;

    public Events(Vertx vertx) { this.vertx = vertx; }

    public void publish(String type, JsonObject payload) {
        vertx.eventBus().publish(ADDRESS, new DomainEvent(UUID.randomUUID().toString(), type, Utc.now(), payload).json());
    }

    public void audit(JsonObject entry) {
        vertx.eventBus().send(AUDIT, entry.copy());
        String action = entry.getString("action");
        String type = switch (action) {
            case "login" -> "auth.login";
            case "logout" -> "auth.logout";
            case "refreshTokens" -> "auth.refresh";
            case "revokeOnlineSession" -> "session.revoked";
            case "ledger.hold.auto_expire" -> "ledger.hold.autoexpire";
            default -> entry.getString("module") + "." + action.toLowerCase(java.util.Locale.ROOT);
        };
        if ("FAILED".equals(entry.getString("status"))) type += ".failed";
        publish(type, new JsonObject().put("module", entry.getValue("module"))
                .put("status", entry.getValue("status")).put("requestId", entry.getValue("requestId")));
    }
}
