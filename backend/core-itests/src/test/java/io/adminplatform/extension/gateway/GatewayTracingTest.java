package io.adminplatform.extension.gateway;

import io.opentelemetry.api.trace.*;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.ArrayList;
import java.util.Collection;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GatewayTracingTest {
    @Test void propagatesDistinctAttemptSpansWithoutExceptionMessages() {
        var spans = new ArrayList<SpanData>();
        SpanExporter exporter = new SpanExporter() {
            public CompletableResultCode export(Collection<SpanData> batch) {
                spans.addAll(batch);
                return CompletableResultCode.ofSuccess();
            }
            public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
            public CompletableResultCode shutdown() { return flush(); }
        };
        try (var sdk = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var tracing = new GwTracing(sdk);
            var inbound = SpanContext.createFromRemoteParent("a".repeat(32), "b".repeat(16), TraceFlags.getSampled(), TraceState.getDefault());
            var server = tracing.server(Context.root().with(Span.wrap(inbound)));
            var diagnostics = new GwDiagnostics();
            diagnostics.attach(tracing.new Trace(server));
            diagnostics.preflight();
            diagnostics.checked(false);
            var location = new GwFailureLocation();
            diagnostics.begin(1, 2, 3);
            var first = diagnostics.traceparent("");
            assertTrue(first.startsWith("00-" + inbound.getTraceId() + "-"));
            location.failure(new java.net.ConnectException("private-secret"));
            diagnostics.endAttempt(location, "ATTEMPT_FAILED", "CHANNEL_FAILURE");
            location.beginAttempt(true);
            diagnostics.begin(2, 3, 4);
            assertNotEquals(first, diagnostics.traceparent(""));
            var data = diagnostics.finish(location, 200, null);
            assertFalse(data.encode().contains("private-secret"));
            assertFalse(spans.toString().contains("private-secret"));
            assertEquals(4, spans.size());
            for (int i = 0; i < 3; i++) assertEquals(server.getSpanContext().getSpanId(), spans.get(i).getParentSpanId());
            assertEquals(inbound.getSpanId(), spans.getLast().getParentSpanId());
            assertEquals(StatusCode.ERROR, spans.get(1).getStatus().getStatusCode());
        }
    }
}
