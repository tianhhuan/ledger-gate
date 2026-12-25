package io.adminplatform.extension.gateway;

import io.adminplatform.infra.TraceContext;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import java.math.BigInteger;
import java.time.Instant;
import java.util.concurrent.TimeUnit;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;
import static io.adminplatform.extension.gateway.GwPricingCalculator.Usage;

final class GwExchange {
    final RoutingContext ctx;
    final String sessionId;
    final Protocol protocol;
    final RouteType type;
    final String action;
    final String apiSurfaceOverride;
    final byte[] clientAddress;
    final String clientIp;
    private final Instant created = Instant.now();
    private final long started = System.nanoTime();
    Key key;
    Route route;
    Target target;
    ProviderKey providerKey;
    GwLatencyTracker latencyTracker;
    Runnable onSuccess = () -> {};
    JsonObject body;
    GwMultipartRewriter multipartRewriter;
    String model;
    String projectCode;
    boolean streaming;
    boolean committed;
    final GwDiagnostics diagnostics = new GwDiagnostics();
    final GwFailureLocation location = new GwFailureLocation();
    boolean transcoded;
    private boolean finished;
    Runnable cancel = () -> {};
    GwUsageParser parser;
    Usage overrideUsage;
    Long overrideImages;
    Integer audioDurationMs;
    boolean audioDurationEstimated;
    Integer inputCharCount;
    Long ttft;
    long responseBytes;
    long requestBytes;

    GwExchange(RoutingContext ctx, Protocol protocol, RouteType type, String action, String model,
               String apiSurfaceOverride, byte[] clientAddress) {
        this.ctx = ctx;
        this.sessionId = type == RouteType.CHAT ? GwSessionHeaders.extract(ctx.request().headers()) : null;
        this.protocol = protocol;
        this.type = type;
        this.action = action;
        this.model = model;
        this.apiSurfaceOverride = apiSurfaceOverride;
        this.clientAddress = clientAddress;
        this.clientIp = GwCidr.format(clientAddress);
        ctx.addEndHandler(result -> {
            if (!finished && (result.failed() || !ctx.response().ended())) {
                complete(499, "CLIENT_DISCONNECTED");
                cancel.run();
            }
        });
    }

    boolean isResponsesApi() { return "RESPONSES".equals(apiSurfaceOverride); }

    boolean done() { return finished; }

    void error(int status, String code, String message) {
        if (finished) return;
        GwMetricsRegistry.rejected(ctx, code);
        complete(status, code);
        ctx.response().setStatusCode(status).putHeader("Content-Type", "application/json")
                .end(GwErrors.body(protocol, status, code, message).toBuffer());
    }

    void recordTtft(long millis) {
        recordTtft(millis, true);
    }

    void recordTtft(long millis, boolean sample) {
        ttft = millis;
        GwMetricsRegistry.ttft(ctx, millis);
        if (sample && target != null && latencyTracker != null) latencyTracker.record(target.id(), millis);
    }

    void resetTtft() {
        ttft = null;
        GwMetricsRegistry.ttft(ctx, null);
    }

    private String apiSurface() {
        if (apiSurfaceOverride != null) return apiSurfaceOverride;
        if (type == null) return "DEFAULT";
        return switch (type) {
            case CHAT -> switch (protocol) {
                case OPENAI -> "CHAT_COMPLETIONS";
                case ANTHROPIC -> "MESSAGES";
                case GEMINI -> "GENERATE_CONTENT";
            };
            case EMBEDDING -> "EMBEDDINGS";
            case IMAGE -> "IMAGES";
            case AUDIO_STT -> "AUDIO_STT";
            case AUDIO_TTS -> "AUDIO_TTS";
            default -> "DEFAULT";
        };
    }

    void complete(int status, String error) {
        if (finished) return;
        finished = true;
        if (parser != null) parser.finish();
        boolean billableResponse = error == null && status >= 200 && status < 300;
        if (billableResponse && streaming && type == RouteType.CHAT && parser != null) {
            error = parser.streamError(isResponsesApi() && !transcoded);
        }
        var details = diagnostics.finish(location, status, error);
        GwMetricsRegistry.outcome(ctx, status, error);
        if (billableResponse && error == null) onSuccess.run();
        Usage usage = overrideUsage != null ? overrideUsage : (parser == null ? null : parser.usage());
        Long parsedImages = overrideImages != null ? overrideImages : (parser == null ? null : parser.images());
        String routeMode = route == null ? "TOKEN" : route.price().mode();
        boolean estimated;
        if (!billableResponse) {
            estimated = false;
        } else if (type == RouteType.IMAGE) {
            estimated = parsedImages == null;
        } else if (type == RouteType.AUDIO_STT) {
            estimated = "TOKEN".equals(routeMode) ? usage == null : (audioDurationEstimated || audioDurationMs == null);
        } else if (type == RouteType.AUDIO_TTS) {
            estimated = "TOKEN".equals(routeMode) ? usage == null : inputCharCount == null;
        } else {
            estimated = usage == null;
        }
        if (usage == null) {
            usage = estimated && type != RouteType.IMAGE && type != RouteType.AUDIO_STT && type != RouteType.AUDIO_TTS
                    ? new Usage((requestBytes + 3) / 4, (responseBytes + 3) / 4, 0, 0, 0) : Usage.ZERO;
        }
        long images = parsedImages == null ? 0 : parsedImages;
        if (parsedImages == null && estimated && type == RouteType.IMAGE) images = imageCount();
        BigInteger billed = BigInteger.ZERO;
        BigInteger cost = BigInteger.ZERO;
        boolean partialUsage = committed && (overrideUsage != null || overrideImages != null
                || (parser != null && (parser.usage() != null || parsedImages != null)));
        if (target != null && (billableResponse || partialUsage)) {
            String size = spec("size");
            String quality = spec("quality");
            long durMs = audioDurationMs != null ? audioDurationMs : 0L;
            long chars = inputCharCount != null ? inputCharCount : 0L;
            billed = route.price().calculate(usage, images, size, quality, durMs, chars);
            cost = target.upstreamPrice().calculate(usage, images, size, quality, durMs, chars);
        }
        String resolvedProjectCode = projectCode != null ? projectCode : (key == null ? "" : key.projectCode());
        var event = new UsageRecordEvent(TraceContext.persistenceRequestId(ctx.get("requestId")), key == null ? null : key.id(),
                key == null ? null : key.ownerId(), key == null ? null : key.deptId(), route == null ? null : route.id(),
                target == null ? null : target.provider().id(), type == null ? null : type.name(), protocol.name(),
                target == null ? null : target.provider().protocol().name(), transcoded, model, target == null ? null : target.model(),
                streaming, status, error, usage.input(), usage.output(), usage.reasoning(), usage.cacheRead(), usage.cacheWrite(),
                estimated, billed, cost, ttft, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                clientIp, created,
                providerKey == null || providerKey.id() <= 0 ? null : providerKey.id(), apiSurface(),
                audioDurationMs, inputCharCount, resolvedProjectCode, ctx.get("traceId"),
                location.failureStage(error), error == null ? null : location.upstreamStatus, details);
        ctx.vertx().eventBus().publish(UsageRecordEvent.ADDRESS, event.json());
    }

    private long imageCount() {
        return body != null && body.getValue("n") instanceof Number count ? Math.max(0, count.longValue()) : 1;
    }

    private String spec(String name) {
        return body != null && body.getValue(name) instanceof String value ? value : "";
    }
}
