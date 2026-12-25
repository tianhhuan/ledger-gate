package io.adminplatform.extension.gateway;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.*;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.vertx.core.MultiMap;
import io.vertx.ext.web.RoutingContext;
import java.time.Duration;
import java.util.List;
import org.slf4j.LoggerFactory;

/** Explicit parentage across Vert.x callbacks; no payloads, URLs, messages or credentials. */
final class GwTracing {
    private final SdkTracerProvider sdk;
    private final Tracer tracer;
    private static final TextMapGetter<MultiMap> GETTER = new TextMapGetter<>() {
        public Iterable<String> keys(MultiMap headers) { return List.of("traceparent"); }
        public String get(MultiMap headers, String name) {
            return "traceparent".equals(name) && headers.getAll(name).size() == 1 ? headers.get(name) : null;
        }
    };

    GwTracing(SdkTracerProvider sdk) {
        this.sdk = sdk;
        this.tracer = sdk.get("ledger-gate.gateway");
    }

    static GwTracing create() {
        String endpoint = System.getenv("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT");
        if (endpoint == null || endpoint.isBlank() || Boolean.parseBoolean(System.getenv("OTEL_SDK_DISABLED"))) return null;
        try {
            double ratio = Double.parseDouble(System.getenv().getOrDefault("OTEL_TRACES_SAMPLER_ARG", "0.1"));
            var sampler = Sampler.parentBased(Sampler.traceIdRatioBased(ratio));
            var exporter = OtlpHttpSpanExporter.builder().setEndpoint(endpoint).setTimeout(Duration.ofSeconds(3)).build();
            return new GwTracing(SdkTracerProvider.builder().setSampler(sampler)
                    .setResource(Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), "ledger-gate")))
                    .addSpanProcessor(BatchSpanProcessor.builder(exporter).setMaxQueueSize(2048).build()).build());
        } catch (RuntimeException | LinkageError unavailable) {
            LoggerFactory.getLogger(GwTracing.class).warn("Tracing unavailable; check OTLP configuration");
            return null;
        }
    }

    void stop() { sdk.shutdown(); }

    void start(GwExchange exchange) {
        RoutingContext ctx = exchange.ctx;
        Context parent = W3CTraceContextPropagator.getInstance().extract(Context.root(), ctx.request().headers(), GETTER);
        Span server = server(parent);
        SpanContext sc = server.getSpanContext();
        if (!sc.isValid()) { server.end(); return; }
        String header = header(sc);
        ctx.put("traceId", sc.getTraceId()).put("traceparent", header);
        ctx.response().putHeader("traceparent", header);
        exchange.diagnostics.attach(new Trace(server));
    }

    Span server(Context parent) {
        return tracer.spanBuilder("gateway.inference").setSpanKind(SpanKind.SERVER).setParent(parent).startSpan();
    }

    private static String header(SpanContext sc) {
        return "00-" + sc.getTraceId() + "-" + sc.getSpanId() + "-" + sc.getTraceFlags().asHex();
    }

    Span batch(List<UsageRecordEvent> events) {
        var builder = tracer.spanBuilder("mysql.gateway.usage.insert").setSpanKind(SpanKind.CLIENT).setNoParent();
        for (var event : events) {
            if (event.diagnostics() == null || event.traceId() == null) continue;
            String span = event.diagnostics().getString("serverSpan");
            if (span != null) builder.addLink(SpanContext.create(event.traceId(), span, TraceFlags.getSampled(), TraceState.getDefault()));
        }
        return builder.startSpan();
    }

    final class Trace {
        private final Span server;
        private final Context parent;
        private Span attempt, redis;
        Trace(Span server) {
            this.server = server;
            parent = Context.root().with(server);
        }
        String sampledSpan() { return server.isRecording() ? server.getSpanContext().getSpanId() : null; }
        void preflight() {
            redis = tracer.spanBuilder("redis.gateway.preflight").setSpanKind(SpanKind.CLIENT).setParent(parent).startSpan();
        }
        void checked(boolean failed) {
            if (redis == null) return;
            if (failed) redis.setStatus(StatusCode.ERROR);
            redis.end();
            redis = null;
        }
        void begin(int number, long provider) {
            attempt = tracer.spanBuilder("gateway.upstream").setSpanKind(SpanKind.CLIENT).setParent(parent)
                    .setAttribute("gateway.attempt", number).setAttribute("gateway.provider_id", provider).startSpan();
        }
        String header(String fallback) {
            return attempt == null ? fallback : GwTracing.header(attempt.getSpanContext());
        }
        void endAttempt(GwFailureLocation location, String error) {
            if (attempt == null) return;
            if (location.upstreamStatus != null) attempt.setAttribute("http.response.status_code", location.upstreamStatus.longValue());
            if (error != null) attempt.setStatus(StatusCode.ERROR).setAttribute("gateway.stage", location.failureStage(error));
            if (location.exception != null) attempt.setAttribute("error.type", location.exception);
            attempt.end();
            attempt = null;
        }
        void finish(int status, String error) {
            checked(true);
            server.setAttribute("http.response.status_code", status);
            if (error != null || status >= 400) server.setStatus(StatusCode.ERROR);
            server.end();
        }
    }
}
