package io.adminplatform.extension.gateway;

import io.vertx.ext.web.RoutingContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.Protocol;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.RouteType;

final class GwMetricsRegistry {
    private static final String PREFIX = "eladmin_gw_";
    private static final String CONTEXT_KEY = GwMetricsRegistry.class.getName();
    private static final String[] STATUS_CLASSES = {"2xx", "4xx", "5xx", "499"};
    private static final RouteType[] ROUTES = RouteType.values();
    private static final Protocol[] PROTOCOLS = Protocol.values();

    private enum Rejection {
        AUTH_FAILED, CIDR_DENIED, ROUTE_TYPE_DENIED, MODEL_DENIED, RPM_LIMIT, TPM_LIMIT, BUDGET_LIMIT,
        CONCURRENCY_KEY, CONCURRENCY_PROJECT
    }

    private final LongAdder[] requests = counters((ROUTES.length + 1) * PROTOCOLS.length * STATUS_CLASSES.length);
    private final LongAdder[] auth = counters(2);
    private final LongAdder[] rejections = counters(Rejection.values().length);
    private final LongAdder[] outcomes = counters(2);

    static void outcome(RoutingContext ctx, int status, String error) {
        RequestMetrics request = ctx.get(CONTEXT_KEY);
        if (request != null) request.registry().outcomes[status >= 200 && status < 300 && error == null ? 0 : 1].increment();
    }

    final LongAdder concurrencyInflight = new LongAdder();
    private final Histogram duration = new Histogram(0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60);
    private final Histogram ttft = new Histogram(0.05, 0.1, 0.25, 0.5, 1, 2, 5, 10, 30);

    void begin(RoutingContext ctx, Protocol protocol, RouteType type) {
        var request = new RequestMetrics(protocol, type);
        ctx.put(CONTEXT_KEY, request);
        ctx.addEndHandler(end -> {
            int status = end.failed() || !ctx.response().ended() ? 499 : ctx.response().getStatusCode();
            if (request.elapsedToFirstToken != null) recordTtft(request.elapsedToFirstToken);
            recordRequest(request.type, request.protocol, status, System.nanoTime() - request.started);
        });
    }

    static void route(RoutingContext ctx, RouteType type) {
        RequestMetrics request = ctx.get(CONTEXT_KEY);
        if (request != null) request.type = type;
    }

    static void ttft(RoutingContext ctx, Long millis) {
        RequestMetrics request = ctx.get(CONTEXT_KEY);
        if (request != null) request.elapsedToFirstToken = millis;
    }

    static void authenticated(RoutingContext ctx) {
        RequestMetrics request = ctx.get(CONTEXT_KEY);
        if (request != null) request.registry().auth[Boolean.TRUE.equals(ctx.get("gw.auth.secondary")) ? 1 : 0].increment();
    }

    static void rejected(RoutingContext ctx, String code) {
        RequestMetrics request = ctx.get(CONTEXT_KEY);
        if (request != null) request.registry().recordRejection(code);
    }

    void recordRejection(String code) {
        Rejection reason = switch (code) {
            case "INVALID_API_KEY" -> Rejection.AUTH_FAILED;
            case "IP_NOT_ALLOWED" -> Rejection.CIDR_DENIED;
            case "ROUTE_TYPE_NOT_ALLOWED" -> Rejection.ROUTE_TYPE_DENIED;
            case "MODEL_NOT_ALLOWED" -> Rejection.MODEL_DENIED;
            case "RPM_EXCEEDED" -> Rejection.RPM_LIMIT;
            case "TPM_EXCEEDED" -> Rejection.TPM_LIMIT;
            case "KEY_MONTHLY_QUOTA_EXCEEDED", "KEY_TOTAL_QUOTA_EXCEEDED",
                 "DEPT_BUDGET_EXCEEDED", "INSUFFICIENT_BUDGET" -> Rejection.BUDGET_LIMIT;
            case "KEY_CONCURRENCY_LIMIT" -> Rejection.CONCURRENCY_KEY;
            case "PROJECT_CONCURRENCY_LIMIT" -> Rejection.CONCURRENCY_PROJECT;
            default -> null;
        };
        if (reason != null) rejections[reason.ordinal()].increment();
    }

    void recordTtft(long millis) { ttft.record(millis * 1_000_000); }

    void recordRequest(RouteType type, Protocol protocol, int status, long nanos) {
        int statusIndex = switch (status / 100) {
            case 2 -> 0;
            case 4 -> status == 499 ? 3 : 1;
            case 5 -> 2;
            default -> -1;
        };
        if (statusIndex >= 0) {
            int route = type == null ? ROUTES.length : type.ordinal();
            requests[index(route, protocol.ordinal(), statusIndex)].increment();
        }
        duration.record(nanos);
    }

    void serve(RoutingContext ctx, byte[] token, Supplier<Gauges> gauges) {
        ctx.response().putHeader("Cache-Control", "no-store");
        if (token.length == 0) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        String authorization = ctx.request().getHeader("Authorization");
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                || !MessageDigest.isEqual(token, authorization.substring(7).getBytes(StandardCharsets.UTF_8))) {
            ctx.response().setStatusCode(401).putHeader("WWW-Authenticate", "Bearer").end();
            return;
        }
        ctx.response().putHeader("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
                .end(render(gauges.get()));
    }

    record Gauges(long circuitOpen, long keysCooling, long snapshotEpoch, long snapshotLoadedAt,
                  long sqlQueue, long redisQueue, int reconcileStatus, long reconcileRunAt, long modelsCooling) {
        Gauges(long circuitOpen, long keysCooling, long snapshotEpoch, long snapshotLoadedAt,
               long sqlQueue, long redisQueue, int reconcileStatus, long reconcileRunAt) {
            this(circuitOpen, keysCooling, snapshotEpoch, snapshotLoadedAt, sqlQueue, redisQueue,
                    reconcileStatus, reconcileRunAt, 0);
        }
    }

    String render(Gauges gauges) {
        var out = new StringBuilder(12_000);
        String req = family(out, "requests_total", "Gateway HTTP requests.", "counter");
        for (int route = 0; route <= ROUTES.length; route++) {
            String type = route == ROUTES.length ? "other" : lower(ROUTES[route]);
            for (Protocol protocol : PROTOCOLS) {
                for (int status = 0; status < STATUS_CLASSES.length; status++) {
                    sample(out, req, labels("route_type", type, "protocol", lower(protocol),
                            "status_class", STATUS_CLASSES[status]), requests[index(route, protocol.ordinal(), status)].sum());
                }
            }
        }
        String outcome = family(out, "inference_outcomes_total", "Logical inference results including interrupted HTTP 200 streams.", "counter");
        sample(out, outcome, labels("result", "success"), outcomes[0].sum());
        sample(out, outcome, labels("result", "failure"), outcomes[1].sum());
        String authName = family(out, "auth_requests_total", "Requests authenticated by virtual key slot.", "counter");
        sample(out, authName, labels("key_slot", "primary"), auth[0].sum());
        sample(out, authName, labels("key_slot", "secondary"), auth[1].sum());
        String reject = family(out, "policy_rejections_total", "Requests rejected by gateway policy.", "counter");
        for (Rejection reason : Rejection.values()) {
            sample(out, reject, labels("reason", lower(reason)), rejections[reason.ordinal()].sum());
        }
        gauge(out, "concurrency_inflight", "Local requests holding a concurrency lease.", concurrencyInflight.sum());
        duration.render(out, "request_duration_seconds", "Gateway request duration in seconds.");
        ttft.render(out, "ttft_seconds", "Time to first token in seconds.");
        gauge(out, "upstream_circuit_open", "Targets with an open circuit.", gauges.circuitOpen());
        gauge(out, "upstream_keys_cooling", "Provider keys in cooldown.", gauges.keysCooling());
        gauge(out, "upstream_key_models_cooling", "Key and upstream model pairs in cooldown.", gauges.modelsCooling());
        gauge(out, "snapshot_epoch", "Epoch of the loaded gateway snapshot.", gauges.snapshotEpoch());
        gauge(out, "snapshot_last_loaded_timestamp_seconds", "Unix timestamp of the last loaded snapshot.", gauges.snapshotLoadedAt());
        String queue = family(out, "ingestion_queue_size", "Pending usage events by ingestion queue.", "gauge");
        sample(out, queue, labels("queue", "sql"), gauges.sqlQueue());
        sample(out, queue, labels("queue", "redis"), gauges.redisQueue());
        gauge(out, "reconcile_last_status", "Last reconciliation status (-1 never run, 0 failed, 1 balanced).", gauges.reconcileStatus());
        gauge(out, "reconcile_last_run_timestamp_seconds", "Unix timestamp of the last completed reconciliation.", gauges.reconcileRunAt());
        return out.toString();
    }

    private final class RequestMetrics {
        final long started = System.nanoTime();
        final Protocol protocol;
        RouteType type;
        Long elapsedToFirstToken;

        RequestMetrics(Protocol protocol, RouteType type) {
            this.protocol = protocol;
            this.type = type;
        }

        GwMetricsRegistry registry() { return GwMetricsRegistry.this; }
    }

    private static int index(int route, int protocol, int status) {
        return (route * PROTOCOLS.length + protocol) * STATUS_CLASSES.length + status;
    }

    private static LongAdder[] counters(int size) {
        var counters = new LongAdder[size];
        for (int i = 0; i < size; i++) counters[i] = new LongAdder();
        return counters;
    }

    private static String lower(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }

    private static String family(StringBuilder out, String name, String help, String type) {
        String fullName = PREFIX + name;
        out.append("# HELP ").append(fullName).append(' ').append(help).append('\n');
        out.append("# TYPE ").append(fullName).append(' ').append(type).append('\n');
        return fullName;
    }

    private static void gauge(StringBuilder out, String name, String help, long value) {
        sample(out, family(out, name, help, "gauge"), "", value);
    }

    private static void sample(StringBuilder out, String name, String labels, long value) {
        out.append(name).append(labels).append(' ').append(value).append('\n');
    }

    private static String labels(String... pairs) {
        var out = new StringBuilder("{");
        for (int i = 0; i < pairs.length; i += 2) {
            if (i > 0) out.append(',');
            out.append(pairs[i]).append("=\"").append(escapeLabel(pairs[i + 1])).append('"');
        }
        return out.append('}').toString();
    }

    static String escapeLabel(String value) {
        return value.replace("\\", "\\\\").replace("\n", "\\n").replace("\"", "\\\"");
    }

    private static final class Histogram {
        private final double[] bounds;
        private final LongAdder[] buckets;
        private final LongAdder totalNanos = new LongAdder();

        Histogram(double... bounds) {
            this.bounds = bounds;
            this.buckets = counters(bounds.length + 1);
        }

        void record(long nanos) {
            double seconds = nanos / 1_000_000_000d;
            int index = Arrays.binarySearch(bounds, seconds);
            buckets[index >= 0 ? index : -index - 1].increment();
            totalNanos.add(nanos);
        }

        void render(StringBuilder out, String name, String help) {
            String fullName = family(out, name, help, "histogram");
            long count = 0;
            for (int i = 0; i < bounds.length; i++) {
                count += buckets[i].sum();
                sample(out, fullName + "_bucket", labels("le", Double.toString(bounds[i])), count);
            }
            count += buckets[bounds.length].sum();
            sample(out, fullName + "_bucket", labels("le", "+Inf"), count);
            out.append(fullName).append("_sum ").append(totalNanos.sum() / 1_000_000_000d).append('\n');
            sample(out, fullName + "_count", "", count);
        }
    }
}
