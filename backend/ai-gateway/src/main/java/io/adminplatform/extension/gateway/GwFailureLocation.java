package io.adminplatform.extension.gateway;

final class GwFailureLocation {
    // Never infer an HTTP response from a local exception.
    String exception;
    String stage = "GATEWAY";
    Integer upstreamStatus;

    void failure(Throwable cause) {
        if (cause instanceof GwFastPath.UpstreamError) return;
        for (int i = 0; i < 5 && cause.getCause() != null; i++) cause = cause.getCause();
        if (cause instanceof java.util.concurrent.TimeoutException || cause instanceof java.net.SocketTimeoutException) {
            if ("CONNECT".equals(stage)) stage = "CONNECT_TIMEOUT";
            else if ("WAIT_RESPONSE".equals(stage)) stage = "FIRST_BYTE_TIMEOUT";
        }
        String name = cause.getClass().getSimpleName();
        exception = name.matches("[A-Za-z][A-Za-z0-9_]{0,79}") ? name : "UnknownException";
    }

    boolean affectsCircuit(Throwable cause) {
        if (cause instanceof GwFastPath.UpstreamError e) return e.status >= 500;
        if (!java.util.Set.of("CONNECT", "WAIT_RESPONSE", "READ_RESPONSE", "CONNECT_TIMEOUT", "FIRST_BYTE_TIMEOUT").contains(stage)) return false;
        for (int i = 0; cause != null && i < 6; i++, cause = cause.getCause()) {
            if (cause instanceof java.io.IOException || cause instanceof java.util.concurrent.TimeoutException
                    || cause instanceof io.vertx.core.http.HttpClosedException
                    || cause instanceof io.vertx.core.http.StreamResetException) return true;
        }
        return false;
    }

    void beginAttempt(boolean direct) {
        exception = null;
        stage = direct ? "PREPARE" : "REQUEST_TRANSCODE";
        upstreamStatus = null;
    }

    void received(int status) {
        upstreamStatus = status;
        stage = status >= 400 ? "UPSTREAM_HTTP" : "READ_RESPONSE";
    }

    void blocked(java.util.Set<GwRouteSelector.BlockedReason> reasons) {
        stage = reasons.size() == 1 ? reasons.iterator().next().name() : "ROUTING";
    }

    void timeout() {
        exception = "TimeoutException";
        stage = "CONNECT".equals(stage) ? "CONNECT_TIMEOUT" : "FIRST_BYTE_TIMEOUT";
    }

    String failureStage(String error) {
        if (error == null) return null;
        return switch (error) {
            case "STREAM_INCOMPLETE", "STREAM_ERROR" -> "STREAM_END";
            case "CLIENT_DISCONNECTED" -> "DOWNSTREAM";
            case "NO_UPSTREAM" -> "GATEWAY".equals(stage) ? "ROUTING" : stage;
            case "UNSUPPORTED_TARGET_PROTOCOL", "session_id_required" -> "ROUTING";
            case "UPSTREAM_RATE_LIMITED" -> upstreamStatus == null && ("GATEWAY".equals(stage) || "ROUTING".equals(stage))
                    ? "COOLDOWN" : stage;
            case "PREFLIGHT_UNAVAILABLE", "RPM_EXCEEDED", "TPM_EXCEEDED", "KEY_MONTHLY_QUOTA_EXCEEDED",
                    "KEY_CONCURRENCY_LIMIT", "PROJECT_CONCURRENCY_LIMIT", "KEY_TOTAL_QUOTA_EXCEEDED", "DEPT_BUDGET_EXCEEDED" -> "PREFLIGHT";
            default -> stage;
        };
    }
}
