package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.Target;

final class GwExecutionEngine {
    private final GwCircuitBreaker breaker;
    private final GwRouteSelector selector;
    private final GwKeyCooldownTracker cooldowns;
    private final GwLatencyTracker latency = new GwLatencyTracker();
    private final GwStickyRouter sticky = new GwStickyRouter();
    private final GwFastPath fastPath;
    private final CrossProtocolGatewayPipeline crossProtocol;
    private final int maxAttempts;

    GwExecutionEngine(GwCircuitBreaker breaker, GwFastPath fastPath, CrossProtocolGatewayPipeline crossProtocol,
                      int maxAttempts, GwKeyCooldownTracker cooldowns) {
        this.breaker = breaker;
        this.cooldowns = cooldowns;
        this.selector = new GwRouteSelector(breaker, cooldowns, latency);
        this.fastPath = fastPath;
        this.crossProtocol = crossProtocol;
        this.maxAttempts = maxAttempts;
    }

    void execute(GwExchange exchange, List<Target> targets) {
        List<Target> compatible = targets.stream()
                .filter(target -> GwUpstreamAdapter.forProtocol(target.provider().protocol()).supports(exchange.type))
                .toList();
        if (!targets.isEmpty() && compatible.isEmpty()) {
            exchange.error(400, "UNSUPPORTED_TARGET_PROTOCOL",
                    "Configured upstream protocol does not support " + exchange.type);
            return;
        }
        exchange.latencyTracker = latency;
        String fingerprint = GwStickyRouter.fingerprint(exchange);
        exchange.onSuccess = () -> {
            long keyId = exchange.providerKey.id();
            cooldowns.recordSuccess(keyId, exchange.target.model());
            breaker.success(exchange.target.id());
            if (!cooldowns.isCoolingDown(keyId, exchange.target.model())) {
                sticky.bind(fingerprint, exchange.target.id(), keyId, exchange.target.model(), exchange.route.stickyTtlSec());
            }
        };
        attempt(exchange, compatible, new Attempts(), fingerprint, null, true, 0);
    }

    private static final class Attempts {
        final Set<Long> targets = new HashSet<>();
        final Set<Long> keys = new HashSet<>();
        final Set<GwKeyCooldownTracker.ModelKey> models = new HashSet<>();
        int count;
    }

    private void attempt(GwExchange exchange, List<Target> targets, Attempts attempts, String fingerprint,
                         GwRouteSelector.Selection previous, boolean allowProbe, int lastFailure) {
        if (exchange.done()) {
            if (previous != null) releaseProbe(previous);
            return;
        }
        GwRouteSelector.Selection selection = null;
        boolean canAttempt = attempts.count < maxAttempts;
        if (previous != null) {
            if (canAttempt) selection = selector.retryKey(previous, attempts.keys, attempts.models);
            if (selection == null) {
                attempts.targets.add(previous.target().id());
                releaseProbe(previous);
            }
        }
        if (canAttempt && selection == null) {
            var binding = sticky.get(fingerprint);
            selection = selector.select(targets, attempts.targets, attempts.keys, attempts.models, allowProbe,
                    exchange.route.routingStrategy(), binding);
            if (binding != null && (selection == null || selection.probe()
                    || selection.target().id() != binding.targetId() || selection.key().id() != binding.providerKeyId())) {
                sticky.invalidate(fingerprint, binding);
            }
        }
        if (selection == null) {
            var reasons = selector.blockedReasons(targets);
            exchange.ctx.put("gw.upstreamBlockedReasons", reasons);
            if (lastFailure == 0) exchange.location.blocked(reasons);
            long retryAfter = selector.rateLimitRetryAfter(targets);
            if (retryAfter > 0) exchange.ctx.response().putHeader("Retry-After", Long.toString(retryAfter));
            if (lastFailure == 0 && retryAfter > 0)
                exchange.error(429, "UPSTREAM_RATE_LIMITED", "Upstream rate limit exceeded");
            else if (lastFailure == 0) exchange.error(503, "NO_UPSTREAM", "No upstream target is available");
            else if (lastFailure == 429) exchange.error(429, "UPSTREAM_RATE_LIMITED", "Upstream rate limit exceeded");
            else if (lastFailure == 401 || lastFailure == 403)
                exchange.error(lastFailure, "UPSTREAM_AUTHORIZATION_FAILED", "Upstream authorization failed");
            else exchange.error(502, "UPSTREAM_UNAVAILABLE", "Upstream request failed");
            return;
        }
        var selected = selection;
        var target = selected.target();
        if (exchange.type == GwConfigSnapshot.RouteType.CHAT && exchange.sessionId == null
                && target.provider().headers().containsValue(GwSessionHeaders.REQUIRED)) {
            exchange.location.upstreamStatus = null;
            exchange.location.exception = null;
            releaseProbe(selected);
            exchange.error(400, "session_id_required", "Session ID is required by the selected provider");
            return;
        }
        exchange.target = target;
        exchange.providerKey = selected.key();
        attempts.count++;
        Future<Void> call;
        boolean useFastPath = exchange.protocol == target.provider().protocol()
                && (!exchange.isResponsesApi() || target.provider().supportsResponsesApi());
        exchange.location.beginAttempt(useFastPath);
        exchange.diagnostics.begin(target.provider().id(), selected.key().id(), target.id());
        if (!useFastPath) {
            if (crossProtocol instanceof GwCrossProtocolPipeline pipeline) {
                call = pipeline.execute(exchange, target);
            } else {
                releaseProbe(selected);
                exchange.location.stage = "UNKNOWN";
                var provider = target.provider();
                var request = new CrossProtocolGatewayPipeline.Request(exchange.ctx, exchange.protocol.name(),
                        provider.protocol().name(), provider.baseUrl(), target.model(), selected.key().apiKey(),
                        GwSessionHeaders.resolve(provider.headers(), exchange.sessionId),
                        provider.timeoutMs(), exchange.body, exchange.streaming);
                Future.succeededFuture(request).compose(crossProtocol::execute).onComplete(result -> {
                    if (result.failed()) exchange.location.failure(result.cause());
                    if (result.succeeded()) exchange.complete(exchange.ctx.response().getStatusCode(), null);
                    else if (result.cause() instanceof UnsupportedOperationException)
                        exchange.error(501, "CROSS_PROTOCOL_UNSUPPORTED", "Cross-protocol conversion is unavailable");
                    else exchange.error(502, "UPSTREAM_UNAVAILABLE", "Upstream request failed");
                });
                return;
            }
        } else {
            exchange.transcoded = false;
            call = fastPath.execute(exchange, target);
        }
        call.onComplete(result -> {
            if (result.succeeded()) {
                if (exchange.committed && exchange.ctx.response().getStatusCode() >= 400) {
                    breaker.success(target.id());
                } else {
                    releaseProbe(selected);
                }
                return;
            }
            if (exchange.done()) {
                releaseProbe(selected);
                return;
            }
            exchange.location.failure(result.cause());
            int upstreamStatus = result.cause() instanceof GwFastPath.UpstreamError error ? error.status : 502;
            boolean keyFailure = !exchange.committed && GwKeyCooldownTracker.isKeyFailure(upstreamStatus);
            if (keyFailure) {
                var error = (GwFastPath.UpstreamError) result.cause();
                cooldowns.recordFailure(selected.key().id(), target.model(), error.failure, error.retryAfter);
                if (error.failure.scope() == GwUpstreamFailure.Scope.KEY) sticky.invalidateKey(selected.key().id());
                else {
                    sticky.invalidateModel(selected.key().id(), target.model());
                    attempts.models.add(new GwKeyCooldownTracker.ModelKey(selected.key().id(), target.model()));
                }
            } else {
                if (exchange.location.affectsCircuit(result.cause())) {
                    breaker.failure(target.id());
                    sticky.invalidateTarget(target.id());
                } else releaseProbe(selected);
                attempts.targets.add(target.id());
            }
            if (exchange.committed) {
                exchange.complete(exchange.ctx.response().getStatusCode(), "UPSTREAM_STREAM_INTERRUPTED");
                exchange.ctx.response().reset();
            } else {
                if (keyFailure && ((GwFastPath.UpstreamError) result.cause()).failure.scope() == GwUpstreamFailure.Scope.KEY)
                    attempts.keys.add(selected.key().id());
                String action = keyFailure ? "COOLDOWN" : exchange.location.affectsCircuit(result.cause())
                        ? "CHANNEL_FAILURE" : "SKIP_TARGET";
                String code = "UPSTREAM_HTTP".equals(exchange.location.stage)
                        ? "UPSTREAM_HTTP_ERROR" : "ATTEMPT_FAILED";
                exchange.diagnostics.endAttempt(exchange.location, code, action);
                attempt(exchange, targets, attempts, fingerprint, keyFailure ? selected : null,
                        allowProbe && !selected.probe(), upstreamStatus);
            }
        });
    }

    private void releaseProbe(GwRouteSelector.Selection selection) {
        if (selection.probe()) breaker.abandonProbe(selection.target().id(), selection.selectedAt());
    }
}
