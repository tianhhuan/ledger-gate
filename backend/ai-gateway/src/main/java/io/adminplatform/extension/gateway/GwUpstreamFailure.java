package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientResponse;
import java.util.Arrays;

/** Unknown 429s prefer model isolation; explicit shared limits override that availability policy. */
record GwUpstreamFailure(Scope scope, int status, String basis) {
    enum Scope { KEY, MODEL }

    static GwUpstreamFailure classify(long providerId, int status, String code) {
        if (status == 429) {
            // Shared restrictions take precedence over all model overrides.
            if (matches(providerId, "keyRateLimitCodes", code))
                return new GwUpstreamFailure(Scope.KEY, status, "configured_shared_code");
            if (matches(providerId, "modelRateLimitCodes", code))
                return new GwUpstreamFailure(Scope.MODEL, status, "configured_model_code");
            String configured = System.getProperty("gw.cooldown.unknown429Scope." + providerId, "MODEL");
            // Invalid configuration fails conservatively rather than silently narrowing scope.
            Scope scope = "MODEL".equalsIgnoreCase(configured.trim()) ? Scope.MODEL : Scope.KEY;
            return new GwUpstreamFailure(scope, status, "unknown_429_policy");
        }
        if (status == 403 && matches(providerId, "modelPermissionCodes", code))
            return new GwUpstreamFailure(Scope.MODEL, status, "configured_model_permission_code");
        return new GwUpstreamFailure(Scope.KEY, status, "authorization_key_fallback");
    }

    private static boolean matches(long providerId, String kind, String code) {
        if (code == null || !code.matches("[A-Za-z0-9_.-]{1,80}")) return false;
        String configured = System.getProperty("gw.cooldown." + kind + "." + providerId, "");
        return Arrays.stream(configured.split(",")).map(String::trim).anyMatch(code::equals);
    }

    /** Bound memory and metadata; never retain or log upstream messages or business payloads. */
    static Future<GwUpstreamFailure> read(HttpClientResponse response, long providerId) {
        Promise<GwUpstreamFailure> result = Promise.promise();
        Buffer body = Buffer.buffer();
        int status = response.statusCode();
        response.exceptionHandler(ignored -> result.tryComplete(classify(providerId, status, null)));
        response.handler(chunk -> {
            if (body.length() + chunk.length() > 16_384) {
                result.tryComplete(classify(providerId, status, null));
                response.request().reset();
            } else if (!result.future().isComplete()) body.appendBuffer(chunk);
        });
        response.endHandler(ignored -> {
            String code = null;
            try {
                var error = body.toJsonObject().getJsonObject("error");
                if (error != null && error.getValue("code") instanceof String value) code = value;
            } catch (RuntimeException ignoredParse) {
                // Malformed, numeric or absent codes use the configured unknown-scope policy.
            }
            result.tryComplete(classify(providerId, status, code));
        });
        response.resume();
        return result.future();
    }
}
