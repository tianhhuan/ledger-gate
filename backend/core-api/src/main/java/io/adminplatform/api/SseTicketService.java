package io.adminplatform.api;

import io.adminplatform.api.AuthCommands.Identity;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;

public interface SseTicketService {
    Future<JsonObject> issueTicket(Identity identity, String purpose);

    Future<Identity> verifySession(String sessionId, String requiredPermission);
}
