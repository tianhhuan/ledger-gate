package io.adminplatform.extension.gateway;

import io.adminplatform.api.AuthCommands.Identity;
import io.adminplatform.api.DataScope;
import io.adminplatform.api.SseTicketService;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

final class GwTrafficStream {
    private static final DateTimeFormatter UTC_TS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final Set<String> FAILURE_CATEGORIES = Set.of(
            "VALIDATION", "AUTHORIZATION", "QUOTA", "RATE_LIMIT", "SAFETY_BLOCK",
            "UPSTREAM_ERROR", "UPSTREAM_TIMEOUT", "CONTENT_UNAVAILABLE", "INTERNAL_ERROR");

    static final String MEDIA_JOB_ADDRESS = "gw.media.job.updated";
    static final String ALERT_TRIGGERED_ADDRESS = "gw.alert.triggered";
    private final Vertx vertx;
    private final Pool pool;
    private final SseTicketService tickets;
    private final Set<Subscriber> subscribers = ConcurrentHashMap.newKeySet();
    private MessageConsumer<JsonObject> consumer;
    private MessageConsumer<JsonObject> mediaConsumer;
    private MessageConsumer<JsonObject> alertConsumer;

    GwTrafficStream(Vertx vertx, Pool pool, SseTicketService tickets) {
        this.vertx = vertx;
        this.pool = pool;
        this.tickets = tickets;
    }

    Future<Void> start() {
        consumer = vertx.eventBus().consumer(UsageRecordEvent.ADDRESS,
                message -> onEvent(UsageRecordEvent.fromJson(message.body())));
        mediaConsumer = vertx.eventBus().consumer(MEDIA_JOB_ADDRESS,
                message -> onMediaJobEvent(message.body()));
        alertConsumer = vertx.eventBus().consumer(ALERT_TRIGGERED_ADDRESS,
                message -> onAlertEvent(message.body()));
        return Future.all(consumer.completion(), mediaConsumer.completion(), alertConsumer.completion()).mapEmpty();
    }

    Future<Void> stop() {
        subscribers.forEach(Subscriber::close);
        subscribers.clear();
        Future<Void> f1 = consumer == null ? Future.succeededFuture() : consumer.unregister();
        Future<Void> f2 = mediaConsumer == null ? Future.succeededFuture() : mediaConsumer.unregister();
        Future<Void> f3 = alertConsumer == null ? Future.succeededFuture() : alertConsumer.unregister();
        return Future.all(f1, f2, f3).mapEmpty();
    }

    int subscriberCount() {
        return subscribers.size();
    }

    Future<JsonObject> issueTicket(RoutingContext ctx) {
        if (tickets == null) return Future.failedFuture("SSE ticket service is not available");
        Identity identity = ctx.get("identity");
        return tickets.issueTicket(identity, "gw:monitor:stream");
    }

    Future<Void> openStream(RoutingContext ctx) {
        Identity identity = ctx.get("identity");
        return GwScope.keys(pool, identity.actor()).map(scope -> {
            HttpServerResponse response = ctx.response();
            if (response.ended() || response.closed()) return null;
            response.setChunked(true)
                    .putHeader("Content-Type", "text/event-stream")
                    .putHeader("Cache-Control", "no-store")
                    .putHeader("X-Accel-Buffering", "no");

            Context context = Vertx.currentContext();
            Subscriber sub = new Subscriber(context, response, scope, identity.sessionId());
            subscribers.add(sub);

            long heartbeat = vertx.setPeriodic(15_000, ignored -> {
                if (sub.closed.get()) return;
                if (tickets != null) {
                    tickets.verifySession(sub.sessionId, "gw:monitor:stream").onComplete(active -> {
                        if (sub.closed.get()) return;
                        if (active.failed() || response.writeQueueFull()) sub.close();
                        else response.write(": heartbeat\n\n").onFailure(err -> sub.close());
                    });
                } else {
                    if (response.writeQueueFull()) sub.close();
                    else response.write(": heartbeat\n\n").onFailure(err -> sub.close());
                }
            });
            sub.timerId = heartbeat;

            ctx.addEndHandler(ignored -> sub.close());
            response.closeHandler(ignored -> sub.close());
            response.exceptionHandler(ignored -> sub.close());
            response.write(": connected\n\n").onFailure(ignored -> sub.close());
            return null;
        });
    }

    private void onEvent(UsageRecordEvent event) {
        if (event.virtualKeyId() == null || event.ownerUserId() == null || event.deptId() == null) return;
        for (Subscriber sub : subscribers) {
            if (sub.closed.get() || !sub.scope.seesUsage(event.ownerUserId(), event.deptId())) continue;
            String frame = formatFrame(event, sub.scope.kind() == DataScope.ALL);
            sendToSubscriber(sub, frame);
        }
    }

    private void onMediaJobEvent(JsonObject payload) {
        if (payload == null) return;
        Long ownerUserId = payload.getLong("ownerUserId");
        Long deptId = payload.getLong("deptId");
        JsonObject job = payload.getJsonObject("job");
        if (ownerUserId == null || deptId == null || job == null) return;
        for (Subscriber sub : subscribers) {
            if (sub.closed.get() || !sub.scope.seesUsage(ownerUserId, deptId)) continue;
            JsonObject data = job.copy();
            if (sub.scope.kind() != DataScope.ALL) {
                data.remove("upstreamCostNanoUsd");
            }
            String occurredAt = data.getString("updatedAt", UTC_TS.format(Instant.now().atOffset(ZoneOffset.UTC)));
            String eventId = data.getString("jobId", "") + ":" + data.getString("status", "") + ":" + occurredAt;
            JsonObject envelope = new JsonObject()
                    .put("id", eventId)
                    .put("type", "gw.media-job.updated")
                    .put("occurredAt", occurredAt)
                    .put("data", data);
            sendToSubscriber(sub, "id: " + eventId + "\nevent: gw.media-job.updated\ndata: " + envelope.encode() + "\n\n");
        }
    }

    private void onAlertEvent(JsonObject event) {
        if (event == null) return;
        String deptIdRaw = event.getString("deptId");
        Long deptId = deptIdRaw == null || deptIdRaw.isBlank() ? null : Long.parseLong(deptIdRaw);
        String eventId = event.getString("id", "");
        String occurredAt = event.getString("triggeredAt", UTC_TS.format(Instant.now().atOffset(ZoneOffset.UTC)));
        JsonObject envelope = new JsonObject()
                .put("id", eventId)
                .put("type", "gw.alert.triggered")
                .put("occurredAt", occurredAt)
                .put("data", event);
        String frame = "id: " + eventId + "\nevent: gw.alert.triggered\ndata: " + envelope.encode() + "\n\n";
        for (Subscriber sub : subscribers) {
            if (sub.closed.get()) continue;
            if (deptId == null) {
                if (sub.scope.kind() != DataScope.ALL) continue;
            } else {
                if (!sub.scope.seesDepartment(deptId)) continue;
            }
            sendToSubscriber(sub, frame);
        }
    }

    private static void sendToSubscriber(Subscriber sub, String frame) {
        Runnable send = () -> {
            if (sub.closed.get() || sub.response.ended() || sub.response.closed()) {
                sub.close();
                return;
            }
            if (sub.response.writeQueueFull()) {
                sub.close();
                return;
            }
            sub.response.write(frame).onFailure(ignored -> sub.close());
        };
        if (sub.context != null) sub.context.runOnContext(ignored -> send.run());
        else send.run();
    }

    private static String formatFrame(UsageRecordEvent event, boolean includeCost) {
        Instant created = event.createdAt() == null ? Instant.now() : event.createdAt();
        String occurredAt = UTC_TS.format(created.atOffset(ZoneOffset.UTC));
        String upstreamProto = event.upstreamProtocol();
        String failureCategory = event.errorCode() != null && FAILURE_CATEGORIES.contains(event.errorCode())
                ? event.errorCode() : null;

        JsonObject tokenUsage = new JsonObject()
                .put("inputTokens", event.inputTokens())
                .put("outputTokens", event.outputTokens())
                .put("cacheReadTokens", event.cacheReadTokens())
                .put("cacheWriteTokens", event.cacheWriteTokens())
                .put("reasoningTokens", event.reasoningTokens());

        JsonObject data = new JsonObject()
                .put("id", event.requestId())
                .put("requestId", event.requestId())
                .put("traceId", event.traceId() == null ? "" : event.traceId())
                .put("occurredAt", occurredAt)
                .put("routeType", event.routeType() == null ? "CHAT" : event.routeType())
                .put("inboundProtocol", event.inboundProtocol() == null ? "OPENAI" : event.inboundProtocol())
                .put("upstreamProtocol", upstreamProto == null || upstreamProto.isEmpty() ? null : upstreamProto)
                .put("transcoded", event.transcoded())
                .put("modelCode", event.modelCode() == null ? "" : event.modelCode())
                .put("providerId", event.providerId() == null ? null : Long.toString(event.providerId()))
                .put("statusCode", event.statusCode())
                .put("virtualKeyId", Long.toString(event.virtualKeyId()))
                .put("deptId", Long.toString(event.deptId()))
                .put("projectCode", event.projectCode() == null ? "" : event.projectCode())
                .put("tokenUsage", tokenUsage)
                .put("ttftMs", event.ttftMs())
                .put("durationMs", event.latencyMs())
                .put("failureCategory", failureCategory)
                .put("errorCode", event.errorCode())
                .put("failureStage", event.failureStage())
                .put("upstreamStatus", event.upstreamStatus())
                .put("billedNanoUsd", (event.billedNanoUsd() == null ? BigInteger.ZERO : event.billedNanoUsd()).toString());
        if (includeCost) {
            data.put("upstreamCostNanoUsd", (event.upstreamCostNanoUsd() == null ? BigInteger.ZERO : event.upstreamCostNanoUsd()).toString());
        }

        JsonObject envelope = new JsonObject()
                .put("id", event.requestId())
                .put("type", "gw.usage.recorded")
                .put("occurredAt", occurredAt)
                .put("data", data);

        return "event: gw.usage.recorded\nid: " + event.requestId() + "\ndata: " + envelope.encode() + "\n\n";
    }

    private final class Subscriber {
        final Context context;
        final HttpServerResponse response;
        final GwScope scope;
        final String sessionId;
        final AtomicBoolean closed = new AtomicBoolean(false);
        volatile long timerId = -1L;

        Subscriber(Context context, HttpServerResponse response, GwScope scope, String sessionId) {
            this.context = context;
            this.response = response;
            this.scope = scope;
            this.sessionId = sessionId;
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            subscribers.remove(this);
            if (timerId != -1L) vertx.cancelTimer(timerId);
            if (!response.ended() && !response.closed()) {
                try { response.end(); } catch (RuntimeException ignored) {}
            }
        }
    }
}
