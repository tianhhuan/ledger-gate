package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.concurrent.TimeUnit;

/** Request-local, event-loop confined. Never store headers, throwable messages or payloads. */
final class GwDiagnostics {
    private final long started = System.nanoTime();
    private final JsonArray attempts = new JsonArray();
    private final JsonObject data = new JsonObject().put("attempts", attempts);
    private long start, connecting, sent, headers, first;
    private JsonObject current;
    private GwTracing.Trace trace;

    void attach(GwTracing.Trace trace) { this.trace = trace; }
    String traceparent(String fallback) { return trace == null ? fallback : trace.header(fallback); }
    void timing(String field, long since) { data.put(field, ms(since, System.nanoTime())); }
    void preflight() { if (trace != null) trace.preflight(); }
    void checked(boolean failed) { if (trace != null) trace.checked(failed); }

    void begin(long provider, long key, long target) {
        start = System.nanoTime();
        if (attempts.isEmpty()) data.put("beforeAttemptMs", ms(started, start));
        connecting = sent = headers = first = 0;
        current = new JsonObject().put("providerId", Long.toString(provider)).put("targetId", Long.toString(target));
        if (key > 0) current.put("providerKeyId", Long.toString(key));
        attempts.add(current);
        if (trace != null) trace.begin(attempts.size(), provider);
    }

    void connecting() { connecting = System.nanoTime(); }
    void sent() { sent = System.nanoTime(); }
    void headers() { headers = System.nanoTime(); }
    void first() { if (first == 0) first = System.nanoTime(); }

    private static long ms(long a, long b) { return TimeUnit.NANOSECONDS.toMillis(b - a); }
    private void interval(String field, long a, long b) {
        if (a != 0 && b != 0) current.put(field, ms(a, b));
    }

    void endAttempt(GwFailureLocation location, String error, String action) {
        if (current == null) return;
        long now = System.nanoTime();
        interval("durationMs", start, now);
        if (connecting != 0 || "PREPARE".equals(location.stage) || "REQUEST_TRANSCODE".equals(location.stage))
            interval("prepareMs", start, connecting == 0 ? now : connecting);
        interval("connectMs", connecting, sent == 0 ? now : sent);
        interval("headersMs", sent, headers == 0 ? now : headers);
        interval("firstDataMs", headers, first == 0 && "FIRST_BYTE_TIMEOUT".equals(location.stage) ? now : first);
        interval("transferMs", first, now);
        current.put("action", action);
        if (location.upstreamStatus != null) current.put("upstreamStatus", location.upstreamStatus);
        if (error != null) current.put("errorCode", error).put("stage", location.failureStage(error));
        if (location.exception != null) current.put("exceptionType", location.exception);
        if (trace != null) trace.endAttempt(location, error);
        current = null;
    }

    JsonObject finish(GwFailureLocation location, int status, String error) {
        endAttempt(location, error, error == null ? "SUCCESS" : "FAILED");
        if (trace != null) {
            if (trace.sampledSpan() != null) data.put("serverSpan", trace.sampledSpan());
            trace.finish(status, error);
        }
        if (location.exception != null) data.put("exceptionType", location.exception);
        return data;
    }
}
