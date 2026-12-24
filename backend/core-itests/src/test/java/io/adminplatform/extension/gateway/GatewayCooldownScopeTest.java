package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.BodyHandler;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayCooldownScopeTest {
    private static final String PROPERTY = "gw.cooldown.modelRateLimitCodes.991";
    private static final GwUpstreamFailure MODEL = new GwUpstreamFailure(GwUpstreamFailure.Scope.MODEL, 429, "test");
    private static final class TestClock extends Clock {
        long now;
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return Instant.ofEpochMilli(now); }
        public long millis() { return now; }
    }
    private static Provider provider(String url) {
        return new Provider(991, Protocol.OPENAI, url, "mock", Map.of(), false, false, 2000,
                true, List.of(new ProviderKey(1, "mock", "mock", 0, 100)));
    }
    private static Target target(long id, Provider provider, String model) {
        return new Target(id, provider, model, 0, 100,
                GwPricingCalculator.routePrice("TOKEN", 0, 0, null, 0, 0, null));
    }
    @Test void classificationIsExplicitBoundedAndNeverNarrows401() {
        System.setProperty(PROPERTY, "model_capacity");
        System.setProperty("gw.cooldown.modelPermissionCodes.991", "model_denied");
        try {
            assertEquals(GwUpstreamFailure.Scope.MODEL, GwUpstreamFailure.classify(991, 429, "model_capacity").scope());
            assertEquals(GwUpstreamFailure.Scope.MODEL, GwUpstreamFailure.classify(991, 403, "model_denied").scope());
            for (String code : List.of("account_quota", "free_group_quota", "model_capacity ", "x".repeat(81)))
                assertEquals(GwUpstreamFailure.Scope.MODEL, GwUpstreamFailure.classify(991, 429, code).scope());
            assertEquals(GwUpstreamFailure.Scope.KEY, GwUpstreamFailure.classify(991, 401, "model_capacity").scope());
            assertEquals(GwUpstreamFailure.Scope.MODEL, GwUpstreamFailure.classify(992, 429, null).scope());
            System.setProperty("gw.cooldown.keyRateLimitCodes.991", "account_quota,model_capacity");
            try {
                assertEquals(GwUpstreamFailure.Scope.KEY, GwUpstreamFailure.classify(991, 429, "account_quota").scope());
                assertEquals(GwUpstreamFailure.Scope.KEY, GwUpstreamFailure.classify(991, 429, "model_capacity").scope());
            } finally { System.clearProperty("gw.cooldown.keyRateLimitCodes.991"); }
            System.setProperty("gw.cooldown.unknown429Scope.992", "KEY");
            try {
                assertEquals(GwUpstreamFailure.Scope.KEY, GwUpstreamFailure.classify(992, 429, null).scope());
                System.setProperty("gw.cooldown.unknown429Scope.992", "invalid");
                assertEquals(GwUpstreamFailure.Scope.KEY, GwUpstreamFailure.classify(992, 429, null).scope());
            } finally { System.clearProperty("gw.cooldown.unknown429Scope.992"); }
        } finally { System.clearProperty(PROPERTY); System.clearProperty("gw.cooldown.modelPermissionCodes.991"); }
    }
    @Test void isolationAliasesSuccessResetExpiryAndConcurrentUpdates() {
        var clock = new TestClock();
        var tracker = new GwKeyCooldownTracker(clock, 300_000);
        var provider = provider("http://localhost");
        var a = target(1, provider, "actual-a");
        var alias = target(2, provider, "actual-a");
        var b = target(3, provider, "actual-b");
        var selector = new GwRouteSelector(new GwCircuitBreaker(3, 1000), tracker, new GwLatencyTracker(clock));
        tracker.recordFailure(1, a.model(), MODEL, null);
        assertNull(selector.select(List.of(a, alias), Set.of(), true));
        assertEquals(b, selector.select(List.of(a, alias, b), Set.of(), true).target());
        tracker.recordSuccess(1, b.model());
        assertTrue(tracker.isCoolingDown(1, a.model()));
        clock.now = 30_000;
        tracker.recordSuccess(1, b.model());
        tracker.recordFailure(1, a.model(), MODEL, null);
        assertEquals(90_000, tracker.modelState(1, a.model()).cooldownUntilEpochMs());
        IntStream.range(0, 100).parallel().forEach(i -> {
            tracker.recordFailure(1, a.model(), MODEL, "60");
            tracker.recordSuccess(1, b.model());
        });
        assertEquals(1, tracker.modelCoolingCount());
        tracker.reset(1);
        assertEquals(0, tracker.modelCoolingCount());
        tracker.recordFailure(1, a.model(), MODEL, null);
        clock.now += 3_630_001;
        tracker.recordFailure(1, a.model(), MODEL, null);
        assertEquals(1, tracker.modelState(1, a.model()).consecutive429s());
        tracker.recordFailure(1, 401, null);
        assertNull(selector.select(List.of(b), Set.of(), true));
        assertEquals(0, selector.rateLimitRetryAfter(List.of(a, b)));
    }
    @Test void concurrentAuthorizationAndRateLimitKeepConservativeReason() {
        var clock = new TestClock(); var tracker = new GwKeyCooldownTracker(clock, 300_000);
        tracker.recordFailure(1, 401, null);
        tracker.recordFailure(1, 429, "60");
        assertEquals(401, tracker.snapshotState(1).lastErrorCode());
        assertEquals(0, tracker.rateLimitRemaining(1, "a"));
        tracker.recordSuccess(1, "b");
        assertTrue(tracker.isCoolingDown(1, "b"));
        tracker.reset(1);
        tracker.recordFailure(1, "a", new GwUpstreamFailure(GwUpstreamFailure.Scope.MODEL, 403, "test"), null);
        tracker.recordFailure(1, "a", MODEL, "60");
        assertEquals(403, tracker.modelState(1, "a").lastErrorCode());
        assertEquals(0, tracker.rateLimitRemaining(1, "a"));
        clock.now = 300_001;
        tracker.recordFailure(1, "a", MODEL, "60");
        assertEquals(429, tracker.modelState(1, "a").lastErrorCode());
        assertEquals(60_000, tracker.rateLimitRemaining(1, "a"));
    }

    @Test void retryAfterDateLongValuesAndStickyInvalidation() {
        var clock = new TestClock();
        var tracker = new GwKeyCooldownTracker(clock, 300_000);
        tracker.recordFailure(1, "a", MODEL, DateTimeFormatter.RFC_1123_DATE_TIME.format(
                Instant.ofEpochSecond(3600).atZone(ZoneOffset.UTC)));
        assertEquals(3_600_000, tracker.modelState(1, "a").cooldownUntilEpochMs());
        tracker.recordFailure(2, 429, "999999999999");
        assertEquals(604_800_000, tracker.snapshotState(2).cooldownUntilEpochMs());
        var sticky = new GwStickyRouter(clock, 10);
        sticky.bind("a", 1, 1, "a", 60);
        sticky.bind("alias", 2, 1, "a", 60);
        sticky.bind("b", 3, 1, "b", 60);
        sticky.invalidateModel(1, "a");
        assertNull(sticky.get("a")); assertNull(sticky.get("alias")); assertNotNull(sticky.get("b"));
        sticky.invalidateKey(1); assertNull(sticky.get("b"));
    }
    @Test void localCooldownRespectsStickyKeyPriorityProbeAndAttemptedPairs() {
        var clock = new TestClock(); var tracker = new GwKeyCooldownTracker(clock, 300_000);
        var base = provider("http://localhost");
        var provider = new Provider(base.id(), base.protocol(), base.baseUrl(), "mock", Map.of(), false, false, 1000,
                true, List.of(new ProviderKey(1, "primary", "mock", 0, 100), new ProviderKey(2, "backup", "mock", 10, 100)));
        var a = target(1, provider, "a"); var b = target(2, provider, "b");
        var breaker = new GwCircuitBreaker(1, 60_000);
        var selector = new GwRouteSelector(breaker, tracker, new GwLatencyTracker(clock));
        var sticky = new GwStickyRouter(clock, 10);
        sticky.bind("a", 1, 1, "a", 60);
        tracker.recordFailure(1, "a", MODEL, null);
        assertEquals(2, selector.select(List.of(a), Set.of(), Set.of(), false,
                RoutingStrategy.CACHE_AFFINITY, sticky.get("a")).key().id());
        assertEquals(1, selector.select(List.of(b), Set.of(), false).key().id());
        tracker.reset(1);
        assertEquals(2, selector.select(List.of(a), Set.of(), Set.of(),
                Set.of(new GwKeyCooldownTracker.ModelKey(1, "a")), false, RoutingStrategy.PRIORITY_WEIGHT, null).key().id());
        breaker.failure(1);
        tracker.recordFailure(1, "a", MODEL, null);
        tracker.recordFailure(2, "a", MODEL, null);
        assertNull(selector.select(List.of(a), Set.of(), true));
        tracker.reset(2);
        var probe = selector.select(List.of(a), Set.of(), true);
        assertNotNull(probe); assertTrue(probe.probe()); assertEquals(2, probe.key().id());
        breaker.abandonProbe(a.id(), probe.selectedAt());
    }

    @Test void boundedHttpMetadataUsesOnlyExactConfiguredStructuredCode() throws Exception {
        var vertx = Vertx.vertx();
        System.setProperty(PROPERTY, "model_capacity");
        System.setProperty("gw.cooldown.modelPermissionCodes.991", "model_denied");
        try {
            var server = await(vertx.createHttpServer().requestHandler(req -> {
                int status = req.path().equals("/auth") ? 401 : req.path().equals("/permission") ? 403 : 429;
                String body = switch (req.path()) {
                    case "/oversized" -> "x".repeat(20_000);
                    case "/invalid" -> "not-json";
                    case "/message" -> new JsonObject().put("error", new JsonObject().put("message", "model_capacity")).encode();
                    case "/permission" -> new JsonObject().put("error", new JsonObject().put("code", "model_denied")).encode();
                    default -> new JsonObject().put("error", new JsonObject().put("code", "model_capacity")).encode();
                };
                req.response().setStatusCode(status).end(body);
            }).listen(0, "127.0.0.1"));
            var client = vertx.createHttpClient();
            for (String path : List.of("/auth", "/permission", "/oversized", "/invalid", "/message", "/rate")) {
                var failure = await(client.request(io.vertx.core.http.HttpMethod.GET, server.actualPort(), "127.0.0.1", path)
                        .compose(request -> request.send()).compose(response -> GwUpstreamFailure.read(response, 991)));
                assertEquals(!path.equals("/auth")
                        ? GwUpstreamFailure.Scope.MODEL : GwUpstreamFailure.Scope.KEY, failure.scope(), path);
            }
        } finally {
            System.clearProperty(PROPERTY); System.clearProperty("gw.cooldown.modelPermissionCodes.991");
            await(vertx.close());
        }
    }

    @Test void catalogAndDiagnosticsMatchBothScopesAndMixedReasons() {
        var clock = new TestClock(); var tracker = new GwKeyCooldownTracker(clock, 300_000);
        var provider = provider("http://localhost");
        var a = target(1, provider, "a"); var b = target(2, provider, "b");
        var price = a.upstreamPrice();
        var ra = new Route(1, "alias-a", "a", RouteType.CHAT, 32, price);
        var rb = new Route(2, "alias-b", "b", RouteType.CHAT, 32, price);
        var snapshot = new GwConfigSnapshot(YearMonth.of(2026, 12), Map.of("alias-a", ra, "alias-b", rb),
                Map.of(1L, List.of(a), 2L, List.of(b)), Map.of(), Map.of(), Map.of());
        var breaker = new GwCircuitBreaker(1, 60_000);
        var catalog = new GwCatalog(null, () -> snapshot, tracker, breaker);
        var selector = new GwRouteSelector(breaker, tracker, new GwLatencyTracker(clock));
        tracker.recordFailure(1, "a", MODEL, "10");
        assertFalse(catalog.isAvailable(snapshot, "alias-a"));
        assertTrue(catalog.isAvailable(snapshot, "alias-b"));
        assertEquals(10, selector.rateLimitRetryAfter(List.of(a)));
        assertEquals(0, selector.rateLimitRetryAfter(List.of(a, b)));
        assertEquals(Set.of(GwRouteSelector.BlockedReason.MODEL_RATE_LIMIT_COOLDOWN), selector.blockedReasons(List.of(a)));
        breaker.failure(2);
        assertFalse(catalog.isAvailable(snapshot, "alias-b"));
        assertEquals(0, selector.rateLimitRetryAfter(List.of(a, b)));
        assertTrue(selector.blockedReasons(List.of(a, b)).contains(GwRouteSelector.BlockedReason.TARGET_CIRCUIT_OPEN));
        tracker.reset(1);
        assertTrue(catalog.isAvailable(snapshot, "alias-a"));
    }

    @Test void capacityOverflowDoesNotEvictActiveRestrictions() {
        var tracker = new GwKeyCooldownTracker(new TestClock(), 300_000);
        for (int i = 0; i < 20_001; i++) tracker.recordFailure(1, "model-" + i, MODEL, null);
        assertEquals(20_000, tracker.modelCoolingCount());
        assertTrue(tracker.isCoolingDown(1));
    }
    @Test void fastAndCrossProtocolHttpIsolationAndFallback() throws Exception {
        for (Protocol inbound : List.of(Protocol.OPENAI, Protocol.ANTHROPIC)) {
            verifyHttp(inbound, false, 429);
            verifyHttp(inbound, true, 429);
            verifyHttp(inbound, false, 403);
            verifyHttp(inbound, true, 403);
            verifyHttp(inbound, false, 401);
        }
    }
    private void verifyHttp(Protocol inbound, boolean modelScope, int failureStatus) throws Exception {
        var vertx = Vertx.vertx();
        var callsA = new AtomicInteger(); var callsB = new AtomicInteger();
        String scopeProperty = failureStatus == 403 ? "gw.cooldown.modelPermissionCodes.991" : PROPERTY;
        if (modelScope && failureStatus == 403) System.setProperty(scopeProperty, "model_capacity");
        else System.clearProperty(PROPERTY);
        if (failureStatus == 429 && !modelScope) System.setProperty("gw.cooldown.unknown429Scope.991", "KEY");
        try {
            var upstream = await(vertx.createHttpServer().requestHandler(req -> req.body().onSuccess(body -> {
                if (!"test-session".equals(req.getHeader("X-Upstream-Session-Id"))) {
                    req.response().setStatusCode(422).end();
                    return;
                }
                String model = body.toJsonObject().getString("model");
                if ("actual-a".equals(model)) {
                    callsA.incrementAndGet();
                    req.response().setStatusCode(failureStatus).putHeader("Retry-After", "60")
                            .end(new JsonObject().put("error", new JsonObject().put("code", "model_capacity")).encode());
                } else {
                    callsB.incrementAndGet();
                    req.response().putHeader("Content-Type", "application/json").end(new JsonObject()
                            .put("id", "mock").put("model", "actual-b").put("object", "chat.completion")
                            .put("choices", new JsonArray().add(new JsonObject().put("index", 0).put("finish_reason", "stop")
                                    .put("message", new JsonObject().put("role", "assistant").put("content", "ok"))))
                            .put("usage", new JsonObject().put("prompt_tokens", 1).put("completion_tokens", 1)).encode());
                }
            })).listen(0, "127.0.0.1"));
            var provider = new Provider(991, Protocol.OPENAI, "http://127.0.0.1:" + upstream.actualPort(), "mock",
                    Map.of("X-Upstream-Session-Id", "{session.id!}"), false, false, 2000,
                    true, List.of(new ProviderKey(1, "mock", "mock", 0, 100)));
            var a = target(1, provider, "actual-a");
            var b = new Target(2, provider, "actual-b", 10, 100, a.upstreamPrice());
            var clock = new TestClock();
            var tracker = new GwKeyCooldownTracker(clock, 300_000);
            var client = vertx.createHttpClient();
            var engine = new GwExecutionEngine(new GwCircuitBreaker(3, 30_000), new GwFastPath(client),
                    new GwCrossProtocolPipeline(client), 3, tracker);
            var limited = new GwExecutionEngine(new GwCircuitBreaker(3, 30_000), new GwFastPath(client),
                    new GwCrossProtocolPipeline(client), 1, tracker);
            var router = Router.router(vertx); router.route().handler(BodyHandler.create());
            router.post().handler(ctx -> {
                String name = ctx.body().asJsonObject().getString("model");
                var price = a.upstreamPrice();
                var route = new Route(1, name, name, RouteType.CHAT, 32, price);
                var exchange = new GwExchange(ctx, inbound, RouteType.CHAT, "generateContent", name, null, null);
                exchange.route = route; exchange.body = ctx.body().asJsonObject();
                (name.equals("limited") ? limited : engine).execute(exchange, name.equals("b") ? List.of(b)
                        : Set.of("fallback", "limited").contains(name) ? List.of(a, b) : List.of(a));
            });
            var server = await(vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1"));
            var http = HttpClient.newHttpClient();
            java.util.function.Function<String, HttpResponse<String>> request = model -> {
                try {
                    String body = new JsonObject().put("model", model).put("max_tokens", 32).put("messages",
                            new JsonArray().add(new JsonObject().put("role", "user").put("content", "test"))).encode();
                    return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.actualPort()
                            + (inbound == Protocol.OPENAI ? "/v1/chat/completions" : "/v1/messages")))
                            .POST(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json")
                            .headers(model.equals("missing") ? "X-Client-Request-Id" : "X-Session-Affinity", "test-session")
                            .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
                } catch (Exception failure) { throw new RuntimeException(failure); }
            };
            var missing = request.apply("missing");
            assertEquals(400, missing.statusCode());
            assertTrue(missing.body().contains("session_id_required"));
            assertEquals(0, callsA.get());
            assertEquals(failureStatus, request.apply("a").statusCode());
            assertEquals(modelScope ? 200 : failureStatus == 429 ? 429 : 503, request.apply("b").statusCode());
            var cooling = request.apply("alias-a");
            assertEquals(failureStatus == 429 ? 429 : 503, cooling.statusCode());
            if (failureStatus == 429) assertEquals("60", cooling.headers().firstValue("Retry-After").orElseThrow());
            else assertTrue(cooling.headers().firstValue("Retry-After").isEmpty());
            assertEquals(1, callsA.get()); assertEquals(modelScope ? 1 : 0, callsB.get());
            assertEquals(modelScope ? 200 : failureStatus == 429 ? 429 : 503, request.apply("fallback").statusCode());
            assertEquals(1, callsA.get()); assertEquals(modelScope ? 2 : 0, callsB.get());
            if (modelScope) {
                tracker.reset(1);
                assertEquals(200, request.apply("fallback").statusCode());
                assertEquals(2, callsA.get()); assertEquals(3, callsB.get());
                tracker.reset(1);
                assertEquals(failureStatus, request.apply("limited").statusCode());
                assertEquals(3, callsA.get()); assertEquals(3, callsB.get());
            }
            // Recovery is driven by a controllable clock, never a sleep or real upstream quota.
            clock.now = 300_001;
            assertEquals(200, request.apply("b").statusCode());
            assertFalse(tracker.isCoolingDown(1, "actual-b"));
        } finally {
            System.clearProperty("gw.cooldown.unknown429Scope.991");
            System.clearProperty(scopeProperty);
            System.clearProperty(PROPERTY);
            await(vertx.close());
        }
    }
    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
