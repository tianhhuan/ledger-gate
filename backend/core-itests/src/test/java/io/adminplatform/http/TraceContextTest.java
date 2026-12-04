package io.adminplatform.http;

import io.adminplatform.infra.TraceContext;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

final class TraceContextTest {
    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PARENT = "00f067aa0ba902b7";

    @ParameterizedTest
    @ValueSource(strings = {"00", "01", "03"})
    void keepsTraceAndFlagsAndCreatesNewSpan(String flags) {
        var result = TraceContext.start("00-" + TRACE + "-" + PARENT + "-" + flags);
        assertEquals(TRACE, result.traceId());
        assertEquals(flags, result.flags());
        assertNotEquals(PARENT, result.spanId());
        assertValid(result);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
            "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-0",
            "00-zbf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
    })
    void replacesInvalidOrMissingContext(String header) {
        var result = TraceContext.start(header);
        assertValid(result);
        assertNotEquals(TRACE, result.traceId());
        assertEquals("01", result.flags());
    }

    @Test void persistenceRequestIdFitsStorage() {
        assertEquals("a".repeat(64), TraceContext.persistenceRequestId("a".repeat(64)));
        for (String input : new String[]{null, "", " ", "a".repeat(65), "a".repeat(128)}) {
            String id = TraceContext.persistenceRequestId(input);
            assertEquals(36, id.length());
            assertEquals(id, UUID.fromString(id).toString());
        }
    }

    private static void assertValid(TraceContext result) {
        assertTrue(result.traceparent().matches("00-[a-f0-9]{32}-[a-f0-9]{16}-[a-f0-9]{2}"));
        assertNotEquals("0".repeat(32), result.traceId());
        assertNotEquals("0".repeat(16), result.spanId());
    }
}
