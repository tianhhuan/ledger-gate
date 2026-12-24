package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonObject;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;

final class GwErrors {
    static JsonObject body(Protocol protocol, int status, String code, String message) {
        String openAiType = switch (status) {
            case 401 -> "authentication_error";
            case 403 -> "permission_error";
            case 429 -> "rate_limit_error";
            default -> status >= 500 ? "server_error" : "invalid_request_error";
        };
        String anthropicType = switch (status) {
            case 401 -> "authentication_error";
            case 403 -> "permission_error";
            case 404 -> "not_found_error";
            case 413 -> "request_too_large";
            case 429 -> "rate_limit_error";
            case 503 -> "overloaded_error";
            default -> status >= 500 ? "api_error" : "invalid_request_error";
        };
        String geminiStatus = switch (status) {
            case 401 -> "UNAUTHENTICATED";
            case 403 -> "PERMISSION_DENIED";
            case 404 -> "NOT_FOUND";
            case 429, 413 -> "RESOURCE_EXHAUSTED";
            case 501 -> "UNIMPLEMENTED";
            case 502, 503 -> "UNAVAILABLE";
            default -> status >= 500 ? "INTERNAL" : "INVALID_ARGUMENT";
        };
        var error = new JsonObject().put("message", message);
        return switch (protocol) {
            case OPENAI -> new JsonObject().put("error", error.put("type", openAiType).putNull("param").put("code", code));
            case ANTHROPIC -> {
                if ("KEY_CONCURRENCY_LIMIT".equals(code) || "PROJECT_CONCURRENCY_LIMIT".equals(code)
                        || "PREFLIGHT_UNAVAILABLE".equals(code) || "session_id_required".equals(code)) {
                    error.put("code", code);
                }
                yield new JsonObject().put("type", "error").put("error", error.put("type", anthropicType));
            }
            case GEMINI -> new JsonObject().put("error", error.put("code", status).put("status", geminiStatus)
                    .put("details", new io.vertx.core.json.JsonArray().add(new JsonObject()
                            .put("@type", "type.googleapis.com/google.rpc.ErrorInfo").put("reason", code))));
        };
    }
}
