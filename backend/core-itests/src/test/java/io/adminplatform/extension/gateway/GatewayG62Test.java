package io.adminplatform.extension.gateway;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;
import static io.adminplatform.extension.gateway.GwPricingCalculator.*;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayG62Test {
    @Test void cooldownUsesRetryAfterClampsBackoffAndClearsAfterSuccess() {
        var clock = new TestClock();
        var tracker = new GwKeyCooldownTracker(clock, 300_000);
        tracker.recordFailure(1, 500, null);
        assertNull(tracker.snapshotState(1));
        tracker.recordFailure(1, 429, "1");
        assertEquals(5_000, tracker.snapshotState(1).cooldownUntilEpochMs());
        clock.advance(5_000);
        assertFalse(tracker.isCoolingDown(1));
        tracker.recordSuccess(1);
        assertNull(tracker.snapshotState(1));

        for (long delay : List.of(30_000L, 60_000L, 120_000L, 300_000L)) {
            tracker.recordFailure(1, 429, "invalid");
            assertEquals(clock.millis() + delay, tracker.snapshotState(1).cooldownUntilEpochMs());
            clock.advance(delay);
        }
        tracker.recordFailure(2, 429, "999");
        assertEquals(clock.millis() + 300_000, tracker.snapshotState(2).cooldownUntilEpochMs());
        tracker.recordFailure(1, 401, "1");
        assertEquals(401, tracker.snapshotState(1).lastErrorCode());
        assertEquals(clock.millis() + 300_000, tracker.snapshotState(1).cooldownUntilEpochMs());
        assertEquals(0, tracker.snapshotState(1).consecutive429s());
        tracker.reset(1);
        assertFalse(tracker.isCoolingDown(1));
    }

    @Test void ttlAndCoolingInvalidateStickySelection() {
        var clock = new TestClock();
        var cooldowns = new GwKeyCooldownTracker(clock, 300_000);
        var latency = new GwLatencyTracker(clock);
        var breaker = new GwCircuitBreaker(1, 60_000);
        var selector = new GwRouteSelector(breaker, cooldowns, latency);
        var sticky = new GwStickyRouter(clock, 2);
        var primary = target(1, 1, List.of(new ProviderKey(10, "a", "test", 0, 100),
                new ProviderKey(11, "b", "test", 10, 100)));
        var secondary = target(2, 2, List.of(new ProviderKey(20, "c", "test", 0, 100)));
        String hash = GwStickyRouter.fingerprint(1, "model", "session", new JsonObject());
        var targets = List.of(primary, secondary);
        sticky.bind(hash, 1, 11, 1);
        assertEquals(11, selector.select(targets, Set.of(), Set.of(), false, RoutingStrategy.CACHE_AFFINITY,
                sticky.get(hash)).key().id());
        clock.advance(1_000);
        assertNull(sticky.get(hash));
        assertEquals(10, selector.select(targets, Set.of(), false).key().id());

        sticky.bind(hash, 1, 11, 60);
        cooldowns.recordFailure(11, 403, null);
        assertEquals(10, selector.select(targets, Set.of(), Set.of(), false, RoutingStrategy.CACHE_AFFINITY,
                sticky.get(hash)).key().id());
        cooldowns.recordFailure(10, 429, "5");
        assertEquals(2, selector.select(targets, Set.of(), Set.of(), false, RoutingStrategy.CACHE_AFFINITY,
                sticky.get(hash)).target().id());
        cooldowns.reset(10);
        breaker.failure(1);
        assertEquals(2, selector.select(targets, Set.of(), Set.of(), false, RoutingStrategy.CACHE_AFFINITY,
                sticky.get(hash)).target().id());
        sticky.bind("second", 2, 20, 5);
        sticky.bind("third", 2, 20, 5);
        assertNull(sticky.get(hash));
        sticky.invalidateKey(20);
        assertNull(sticky.get("second"));
        assertNull(sticky.get("third"));
    }

    @Test void fingerprintScopesByVirtualKeyAndModelAndBoundsUtf8Prefix() {
        String prefix = "界".repeat(1_365) + "a";
        var body = new JsonObject().put("messages", new JsonArray().add(new JsonObject()
                .put("role", "system").put("content", prefix + "changed suffix")));
        String hash = GwStickyRouter.fingerprint(1, "model", null, body);
        assertEquals(64, hash.length());
        assertEquals(hash, GwStickyRouter.fingerprint(1, "model", null, new JsonObject().put("system", prefix)));
        assertNotEquals(hash, GwStickyRouter.fingerprint(2, "model", null, body));
        assertNotEquals(hash, GwStickyRouter.fingerprint(1, "other", null, body));
        assertEquals(GwStickyRouter.fingerprint(1, "model", "session", body),
                GwStickyRouter.fingerprint(1, "model", "session", new JsonObject()));
    }

    @Test void latencyWeightedSamplingUsesEwmaAndDoesNotStarveUnsampledTargets() {
        var clock = new TestClock();
        var latency = new GwLatencyTracker(clock);
        var selector = new GwRouteSelector(new GwCircuitBreaker(3, 30_000), new GwKeyCooldownTracker(), latency);
        var fast = target(1, 1, List.of(new ProviderKey(10, "a", "test", 0, 100)));
        var slow = target(2, 1, List.of(new ProviderKey(20, "b", "test", 0, 100)));
        var unseen = target(3, 1, List.of(new ProviderKey(30, "c", "test", 0, 100)));
        latency.record(1, 40);
        latency.record(1, 80);
        latency.record(2, 1_000);
        assertEquals(50.0, latency.sample(1).ewmaTtftMs());
        assertEquals(2, latency.sample(1).sampleCount());
        var counts = new int[4];
        for (int i = 0; i < 3_000; i++) {
            var pick = selector.select(List.of(fast, slow, unseen), Set.of(), Set.of(), false, RoutingStrategy.LEAST_LATENCY, null);
            counts[(int) pick.target().id()]++;
        }
        assertTrue(counts[1] > 2_100);
        assertTrue(counts[3] > 100);
        clock.advance(600_001);
        assertNull(latency.sample(1));
        latency.record(1, 75);
        assertEquals(1, latency.sample(1).sampleCount());
    }

    @Test void tierThresholdUsesAllPromptComponentsAndIndependentPurchasePricing() {
        var route = routePrice("TOKEN", 1_000_000, 2_000_000, null, 3_000_000, 4_000_000,
                new JsonObject().put("tieredPricing", tier(10, "10000000")));
        var purchase = route.override(new JsonObject().put("tieredPricing", tier(11, "40000000")));
        var boundary = new Usage(5, 2, 3, 3, 2);
        var above = new Usage(6, 2, 3, 3, 2);
        assertEquals(BigInteger.valueOf(32), route.calculate(boundary, 0, null, null));
        assertEquals(BigInteger.valueOf(330), route.calculate(above, 0, null, null));
        assertEquals(BigInteger.valueOf(33), purchase.calculate(above, 0, null, null));
        assertEquals(BigInteger.valueOf(550), purchase.calculate(new Usage(7, 2, 3, 3, 2), 0, null, null));
        var inherited = route.override(new JsonObject().put("inputPriceNanoUsdPerMillionTokens", "9000000"));
        assertEquals(route.calculate(above, 0, null, null), inherited.calculate(above, 0, null, null));
    }

    private static Target target(long id, int priority, List<ProviderKey> keys) {
        var provider = new Provider(id, Protocol.OPENAI, "http://localhost", "test", Map.of(),
                false, false, 1_000, true, keys);
        return new Target(id, provider, "upstream", priority, 100, null);
    }

    private static JsonObject tier(int threshold, String input) {
        return new JsonObject().put("longContextThresholdTokens", threshold).put("inputPriceNanoUsd", input)
                .put("outputPriceNanoUsd", "20000000").putNull("reasoningPriceNanoUsd")
                .put("cacheReadPriceNanoUsd", "30000000").put("cacheWritePriceNanoUsd", "40000000");
    }

    private static final class TestClock extends Clock {
        private long millis;
        void advance(long delta) { millis += delta; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis); }
        @Override public long millis() { return millis; }
    }
}
