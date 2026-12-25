package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GatewayFailureStageTest {
    @Test void distinguishesUpstreamAndCooldownAndResetsOnRetry() {
        var location = new GwFailureLocation();
        assertEquals("COOLDOWN", location.failureStage("UPSTREAM_RATE_LIMITED"));
        location.blocked(java.util.Set.of(GwRouteSelector.BlockedReason.KEY_RATE_LIMIT_COOLDOWN));
        assertEquals("KEY_RATE_LIMIT_COOLDOWN", location.failureStage("UPSTREAM_RATE_LIMITED"));
        location.blocked(java.util.Set.of(GwRouteSelector.BlockedReason.TARGET_CIRCUIT_OPEN));
        assertEquals("TARGET_CIRCUIT_OPEN", location.failureStage("NO_UPSTREAM"));
        location.beginAttempt(true);
        location.received(429);
        assertEquals("UPSTREAM_HTTP", location.failureStage("UPSTREAM_RATE_LIMITED"));
        location.beginAttempt(false);
        assertNull(location.upstreamStatus);
        assertEquals("REQUEST_TRANSCODE", location.failureStage("INVALID_REQUEST"));
        location.received(200);
        assertEquals("READ_RESPONSE", location.failureStage("UPSTREAM_STREAM_INTERRUPTED"));
        assertEquals("DOWNSTREAM", location.failureStage("CLIENT_DISCONNECTED"));
        assertNull(location.failureStage(null));
    }

    @Test void timeoutDoesNotInventAnUpstream504() {
        var location = new GwFailureLocation();
        location.stage = "WAIT_RESPONSE";
        location.timeout();
        assertNull(location.upstreamStatus);
        assertEquals("FIRST_BYTE_TIMEOUT", location.failureStage("UPSTREAM_UNAVAILABLE"));
        location.beginAttempt(true);
        location.received(504);
        assertEquals("UPSTREAM_HTTP", location.failureStage("UPSTREAM_UNAVAILABLE"));
        assertEquals(504, location.upstreamStatus);
    }

    @Test void eventRoundTrip() {
        var event = UsageRecordEvent.fromJson(new JsonObject().put("createdAt", "2026-01-01T00:00:00Z")
                .put("failureStage", "UPSTREAM_HTTP").put("upstreamStatus", 503).put("statusCode", 502));
        var copy = UsageRecordEvent.fromJson(event.json());
        assertEquals("UPSTREAM_HTTP", copy.failureStage());
        assertEquals(503, copy.upstreamStatus());
        assertEquals(502, copy.statusCode());
    }

    @Test void localExceptionsDoNotTripCircuitsOrLeakMessages() {
        var location = new GwFailureLocation();
        var failure = new java.io.IOException("secret token");
        location.stage = "RESPONSE_TRANSCODE";
        location.failure(failure);
        assertFalse(location.affectsCircuit(failure));
        assertEquals("IOException", location.exception);
        location.stage = "DOWNSTREAM";
        assertFalse(location.affectsCircuit(failure));
        location.stage = "CONNECT";
        assertTrue(location.affectsCircuit(new java.net.ConnectException()));
        assertFalse(location.affectsCircuit(new IllegalStateException()));
        assertTrue(location.affectsCircuit(new GwFastPath.UpstreamError(503)));
        assertFalse(location.affectsCircuit(new GwFastPath.UpstreamError(429)));
    }

    @Test void checksProtocolSpecificTerminalsAcrossChunkBoundaries() {
        assertNull(stream("OPENAI", false, "data: [DONE]\n\n"));
        assertEquals("STREAM_INCOMPLETE", stream("OPENAI", true, "data: [DONE]\n\n"));
        assertNull(stream("OPENAI", true, "data: {\"type\":\"response.completed\"}\n\n"));
        assertEquals("STREAM_ERROR", stream("OPENAI", true, "event: response.failed\ndata: {}\n\ndata: [DONE]\n\n"));
        assertEquals("STREAM_ERROR", stream("OPENAI", false, "data: {\"error\":{}}\n\ndata: [DONE]\n\n"));
        assertNull(stream("ANTHROPIC", false, "event: message_stop\r\ndata: {}\r\n\r\n"));
        assertEquals("STREAM_INCOMPLETE", stream("ANTHROPIC", false, "data: {}\n\n"));
        String gemini = "{\"candidates\":[{\"finishReason\":\"STOP\"}]}";
        assertNull(stream("GEMINI", false, "data: " + gemini + "\n\n"));
        assertNull(stream("GEMINI", false, "[" + gemini + "]"));
        assertEquals("STREAM_INCOMPLETE", stream("GEMINI", false, "[" + gemini));
    }

    private String stream(String protocol, boolean responses, String input) {
        var parser = new GwUsageParser(GwConfigSnapshot.Protocol.valueOf(protocol), !input.startsWith("["), false);
        for (byte b : input.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            parser.accept(io.vertx.core.buffer.Buffer.buffer(new byte[]{b}));
        parser.finish();
        return parser.streamError(responses);
    }
}
