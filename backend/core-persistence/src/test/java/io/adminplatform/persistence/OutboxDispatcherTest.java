package io.adminplatform.persistence;

import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.OutboxEvent;
import io.adminplatform.api.OutboxHandler;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class OutboxDispatcherTest {
    private Vertx vertx;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (vertx != null) {
            await(vertx.close());
        }
    }

    @Test
    void deliversEventAndMarksDone() throws Exception {
        var store = new InMemoryOutboxStore();
        Instant now = Instant.parse("2026-12-04T01:00:00Z");
        store.events.add(new OutboxEvent(1L, "mall.order.created", "order:1",
                new JsonObject().put("orderId", "1"), 0, 8, now, "trace-1", now));

        var handled = new ArrayList<OutboxEvent>();
        OutboxHandler handler = event -> {
            handled.add(event);
            return Future.succeededFuture();
        };

        var dispatcher = new OutboxDispatcher(vertx, store, Map.of("mall.order.created", handler),
                1_000L, 10, Duration.ofSeconds(60), Duration.ofSeconds(10),
                "node-test", System::nanoTime, () -> 0.5);

        await(dispatcher.pollOnce());

        assertEquals(1, handled.size());
        assertEquals(1L, handled.getFirst().id());
        assertEquals(List.of("DONE:1:node-test"), store.transitions);
    }

    @Test
    void retriesWithExponentialBackoffAndTransitionsToDeadAtMaxRetries() throws Exception {
        var store = new InMemoryOutboxStore();
        Instant fixedNow = Instant.parse("2026-12-04T01:00:00Z");
        OutboxHandler failingHandler = event -> Future.failedFuture(new IllegalStateException("downstream timeout"));
        var dispatcher = new OutboxDispatcher(vertx, store, Map.of("mall.order.close", failingHandler),
                1_000L, 10, Duration.ofSeconds(60), Duration.ofSeconds(10),
                "node-test", System::nanoTime, () -> 0.5);

        // retryCount=0, maxRetries=3 -> retry #1 with 5s delay
        store.events.add(new OutboxEvent(10L, "mall.order.close", "order:10",
                new JsonObject(), 0, 3, fixedNow, "trace-10", fixedNow));
        await(dispatcher.pollOnce());

        // retryCount=1, maxRetries=3 -> retry #2 with 10s delay
        store.events.add(new OutboxEvent(10L, "mall.order.close", "order:10",
                new JsonObject(), 1, 3, fixedNow, "trace-10", fixedNow));
        await(dispatcher.pollOnce());

        // retryCount=2, maxRetries=3 -> reaches maxRetries (3) -> DEAD
        store.events.add(new OutboxEvent(10L, "mall.order.close", "order:10",
                new JsonObject(), 2, 3, fixedNow, "trace-10", fixedNow));
        await(dispatcher.pollOnce());

        assertEquals(List.of(
                "RETRY:10:node-test:" + Duration.ofSeconds(5) + ":downstream timeout",
                "RETRY:10:node-test:" + Duration.ofSeconds(10) + ":downstream timeout",
                "DEAD:10:node-test:null:downstream timeout"
        ), store.transitions);

        assertEquals(Duration.ofSeconds(5), OutboxDispatcher.baseBackoffDelay(0));
        assertEquals(Duration.ofSeconds(10), OutboxDispatcher.baseBackoffDelay(1));
        assertEquals(Duration.ofSeconds(20), OutboxDispatcher.baseBackoffDelay(2));
        assertEquals(Duration.ofMinutes(30), OutboxDispatcher.baseBackoffDelay(9));
        assertEquals(Duration.ofMinutes(30), OutboxDispatcher.baseBackoffDelay(20));
    }

    @Test
    void backoffJitterStaysWithinFifteenPercentAndValidatesFromContextSettings() {
        assertEquals(Duration.ofMillis(4_250), OutboxDispatcher.backoffDelay(0, 0.0));
        assertEquals(Duration.ofMillis(5_000), OutboxDispatcher.backoffDelay(0, 0.5));
        assertEquals(Duration.ofMillis(5_750), OutboxDispatcher.backoffDelay(0, 1.0));

        for (int retry = 0; retry <= 12; retry++) {
            long baseMs = OutboxDispatcher.baseBackoffDelay(retry).toMillis();
            long minMs = Math.max(1_000L, Math.round(baseMs * 0.85));
            long maxMs = Math.round(baseMs * 1.15);
            for (int i = 0; i < 25; i++) {
                long actualMs = OutboxDispatcher.backoffDelay(retry).toMillis();
                assertTrue(actualMs >= minMs && actualMs <= maxMs,
                        "Expected backoff within [" + minMs + ", " + maxMs + "] but got " + actualMs);
            }
        }

        Pool dummyPool = (Pool) Proxy.newProxyInstance(
                Pool.class.getClassLoader(), new Class<?>[]{Pool.class}, (proxy, method, args) -> null);
        OutboxRepository repo = new OutboxRepository(dummyPool);

        // handlerTimeout >= lease must fail.
        assertThrows(IllegalArgumentException.class, () -> OutboxDispatcher.fromContext(vertx, repo,
                new ExtensionContext(Map.of("OUTBOX_LEASE_MS", "10000", "OUTBOX_HANDLER_TIMEOUT_MS", "10000"))));
        assertThrows(IllegalArgumentException.class, () -> OutboxDispatcher.fromContext(vertx, repo,
                new ExtensionContext(Map.of("OUTBOX_LEASE_MS", "5000", "OUTBOX_HANDLER_TIMEOUT_MS", "10000"))));
        // batchSize > MAX_BATCH_SIZE must fail.
        assertThrows(IllegalArgumentException.class, () -> OutboxDispatcher.fromContext(vertx, repo,
                new ExtensionContext(Map.of("OUTBOX_BATCH_SIZE", "101"))));
        // Non-positive handler timeout must fail.
        assertThrows(IllegalArgumentException.class, () -> OutboxDispatcher.fromContext(vertx, repo,
                new ExtensionContext(Map.of("OUTBOX_HANDLER_TIMEOUT_MS", "0"))));
        // Valid settings succeed.
        assertNotNull(OutboxDispatcher.fromContext(vertx, repo,
                new ExtensionContext(Map.of(
                        "OUTBOX_POLL_INTERVAL_MS", "500",
                        "OUTBOX_BATCH_SIZE", "10",
                        "OUTBOX_LEASE_MS", "60000",
                        "OUTBOX_HANDLER_TIMEOUT_MS", "10000"))));
    }

    @Test
    void truncatesErrorSafelyOnUnicodeCodePointBoundaries() {
        assertNull(OutboxRepository.truncateError(null));
        assertEquals("short error", OutboxRepository.truncateError("short error"));

        String longAscii = "a".repeat(600);
        String truncatedAscii = OutboxRepository.truncateError(longAscii);
        assertEquals(512, truncatedAscii.length());
        assertEquals(512, truncatedAscii.codePointCount(0, truncatedAscii.length()));

        // Place 4-byte emoji and CJK Extension B characters right across the 512 code point boundary.
        String emojiBoundary = "x".repeat(511) + "\uD83D\uDE80" + "\uD840\uDC00" + "tail";
        String truncatedEmoji = OutboxRepository.truncateError(emojiBoundary);
        assertEquals(512, truncatedEmoji.codePointCount(0, truncatedEmoji.length()));
        assertEquals("x".repeat(511) + "\uD83D\uDE80", truncatedEmoji);
        assertFalse(Character.isHighSurrogate(truncatedEmoji.charAt(truncatedEmoji.length() - 1)));

        String allEmojis = "\uD83D\uDE00".repeat(600);
        String truncatedAllEmojis = OutboxRepository.truncateError(allEmojis);
        assertEquals(512, truncatedAllEmojis.codePointCount(0, truncatedAllEmojis.length()));
        assertEquals(1024, truncatedAllEmojis.length());
        assertFalse(Character.isHighSurrogate(truncatedAllEmojis.charAt(truncatedAllEmojis.length() - 1)));
    }

    @Test
    void skipsPollingWhenNoHandlersAreRegistered() throws Exception {
        var store = new InMemoryOutboxStore();
        var dispatcher = new OutboxDispatcher(vertx, store, Map.of(),
                50L, 10, Duration.ofSeconds(60), Duration.ofSeconds(10),
                "node-test", System::nanoTime, () -> 0.5);

        dispatcher.start();
        assertFalse(dispatcher.isPollingScheduled());
        await(dispatcher.pollOnce());
        assertEquals(0, store.claimCalls.get());
        await(dispatcher.stop());
    }

    @Test
    void preventsReentrantPollingAndWaitsForInFlightBatchOnStop() throws Exception {
        var store = new InMemoryOutboxStore();
        Instant fixedNow = Instant.parse("2026-12-04T01:00:00Z");
        store.events.add(new OutboxEvent(99L, "mall.order.notify", "order:99",
                new JsonObject(), 0, 8, fixedNow, null, fixedNow));

        Promise<Void> gate = Promise.promise();
        OutboxHandler blockingHandler = event -> gate.future();
        var dispatcher = new OutboxDispatcher(vertx, store, Map.of("mall.order.notify", blockingHandler),
                5_000L, 10, Duration.ofSeconds(60), Duration.ofSeconds(10),
                "node-test", System::nanoTime, () -> 0.5);

        Future<Void> firstPoll = dispatcher.pollOnce();
        Future<Void> reentrantPoll = dispatcher.pollOnce();
        await(reentrantPoll);
        assertEquals(1, store.claimCalls.get());

        Future<Void> stopFuture = dispatcher.stop();
        assertFalse(stopFuture.isComplete());

        gate.complete();
        await(firstPoll);
        await(stopFuture);
        assertEquals(List.of("DONE:99:node-test"), store.transitions);
    }

    @Test
    void timesOutHangingHandlerMarksFailedAndContinuesBatch() throws Exception {
        var store = new InMemoryOutboxStore();
        Instant now = Instant.parse("2026-12-04T01:00:00Z");
        store.events.add(new OutboxEvent(101L, "mall.order.hang", "order:101",
                new JsonObject(), 0, 5, now, "trace-101", now));
        store.events.add(new OutboxEvent(102L, "mall.order.hang", "order:102",
                new JsonObject(), 0, 5, now, "trace-102", now));

        OutboxHandler handler = event -> event.id() == 101L
                ? Promise.<Void>promise().future() // never completes
                : Future.succeededFuture();

        var dispatcher = new OutboxDispatcher(vertx, store, Map.of("mall.order.hang", handler),
                1_000L, 10, Duration.ofSeconds(5), Duration.ofMillis(80),
                "node-test", System::nanoTime, () -> 0.5);

        await(dispatcher.pollOnce());

        assertEquals(2, store.transitions.size());
        assertTrue(store.transitions.get(0).startsWith("RETRY:101:node-test:PT5S:Outbox handler timed out"));
        assertEquals("DONE:102:node-test", store.transitions.get(1));

        // Verify polling flag was released and subsequent pollOnce works.
        store.events.add(new OutboxEvent(103L, "mall.order.hang", "order:103",
                new JsonObject(), 0, 5, now, "trace-103", now));
        await(dispatcher.pollOnce());
        assertEquals("DONE:103:node-test", store.transitions.get(2));
    }

    @Test
    void stopMidBatchWaitsForCurrentEventOnlyAndReleasesRemainingLeases() throws Exception {
        var store = new InMemoryOutboxStore();
        Instant now = Instant.parse("2026-12-04T01:00:00Z");
        store.events.add(new OutboxEvent(201L, "mall.order.stop", "order:201", new JsonObject(), 0, 5, now, null, now));
        store.events.add(new OutboxEvent(202L, "mall.order.stop", "order:202", new JsonObject(), 0, 5, now, null, now));
        store.events.add(new OutboxEvent(203L, "mall.order.stop", "order:203", new JsonObject(), 0, 5, now, null, now));

        Promise<Void> firstEventGate = Promise.promise();
        var executedIds = new CopyOnWriteArrayList<Long>();
        OutboxHandler handler = event -> {
            executedIds.add(event.id());
            return event.id() == 201L ? firstEventGate.future() : Future.succeededFuture();
        };

        var dispatcher = new OutboxDispatcher(vertx, store, Map.of("mall.order.stop", handler),
                1_000L, 10, Duration.ofSeconds(60), Duration.ofSeconds(10),
                "node-stop", System::nanoTime, () -> 0.5);

        Future<Void> pollFuture = dispatcher.pollOnce();
        Future<Void> stopFuture = dispatcher.stop();
        assertFalse(stopFuture.isComplete());

        firstEventGate.complete();
        await(pollFuture);
        await(stopFuture);

        assertEquals(List.of(201L), executedIds);
        assertEquals(List.of("DONE:201:node-stop"), store.transitions);
        assertEquals(List.of(List.of(202L, 203L)), store.releasedBatches);
    }

    @Test
    void abortsBatchAndReleasesLeasesWhenRemainingLeaseBudgetIsLow() throws Exception {
        var store = new InMemoryOutboxStore();
        Instant now = Instant.parse("2026-12-04T01:00:00Z");
        store.events.add(new OutboxEvent(301L, "mall.order.lease", "order:301", new JsonObject(), 0, 5, now, null, now));
        store.events.add(new OutboxEvent(302L, "mall.order.lease", "order:302", new JsonObject(), 0, 5, now, null, now));
        store.events.add(new OutboxEvent(303L, "mall.order.lease", "order:303", new JsonObject(), 0, 5, now, null, now));

        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        var executedIds = new CopyOnWriteArrayList<Long>();
        OutboxHandler handler = event -> {
            executedIds.add(event.id());
            // Advance clock by 25s during event 301 so remaining lease (5s) < handlerTimeout (10s).
            fakeNanos.addAndGet(Duration.ofSeconds(25).toNanos());
            return Future.succeededFuture();
        };

        var dispatcher = new OutboxDispatcher(vertx, store, Map.of("mall.order.lease", handler),
                1_000L, 10, Duration.ofSeconds(30), Duration.ofSeconds(10),
                "node-lease", fakeNanos::get, () -> 0.5);

        await(dispatcher.pollOnce());

        assertEquals(List.of(301L), executedIds);
        assertEquals(List.of("DONE:301:node-lease"), store.transitions);
        assertEquals(List.of(List.of(302L, 303L)), store.releasedBatches);
    }

    @Test
    void drainsFullBatchesImmediatelyUntilPartialBatch() throws Exception {
        var store = new InMemoryOutboxStore();
        Instant now = Instant.parse("2026-12-04T01:00:00Z");
        // batchSize=2, 5 events -> should drain in 3 claim calls (2, 2, 1) and stop.
        for (long id = 1; id <= 5; id++) {
            store.events.add(new OutboxEvent(id, "mall.order.drain", "order:" + id, new JsonObject(), 0, 5, now, null, now));
        }

        CountDownLatch allFiveDone = new CountDownLatch(5);
        OutboxHandler handler = event -> {
            allFiveDone.countDown();
            return Future.succeededFuture();
        };

        var dispatcher = new OutboxDispatcher(vertx, store, Map.of("mall.order.drain", handler),
                60_000L, 2, Duration.ofSeconds(60), Duration.ofSeconds(10),
                "node-drain", System::nanoTime, () -> 0.5);

        await(dispatcher.pollOnce());
        assertTrue(allFiveDone.await(5, TimeUnit.SECONDS));
        // Wait briefly for the final markDone and polling reset.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (store.transitions.size() < 5 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(5, store.transitions.size());
        assertEquals(3, store.claimCalls.get());
        await(dispatcher.stop());
    }

    @Test
    void handlesLostLeaseFalseFromMarkDoneAndMarkFailedGracefully() throws Exception {
        var store = new InMemoryOutboxStore();
        store.markResult = false;
        Instant now = Instant.parse("2026-12-04T01:00:00Z");
        store.events.add(new OutboxEvent(401L, "mall.order.lost", "order:401", new JsonObject(), 0, 5, now, null, now));
        store.events.add(new OutboxEvent(402L, "mall.order.lost", "order:402", new JsonObject(), 0, 5, now, null, now));

        OutboxHandler handler = event -> event.id() == 401L
                ? Future.succeededFuture()
                : Future.failedFuture(new IllegalStateException("boom"));

        var dispatcher = new OutboxDispatcher(vertx, store, Map.of("mall.order.lost", handler),
                1_000L, 10, Duration.ofSeconds(60), Duration.ofSeconds(10),
                "node-lost", System::nanoTime, () -> 0.5);

        assertDoesNotThrow(() -> await(dispatcher.pollOnce()));
        assertEquals(2, store.transitions.size());
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static final class InMemoryOutboxStore implements OutboxStore {
        final List<OutboxEvent> events = new CopyOnWriteArrayList<>();
        final List<String> transitions = new CopyOnWriteArrayList<>();
        final List<List<Long>> releasedBatches = new CopyOnWriteArrayList<>();
        final AtomicInteger claimCalls = new AtomicInteger(0);
        volatile boolean markResult = true;

        @Override
        public Future<List<OutboxEvent>> claimBatch(Collection<String> topics, int batchSize, String lockOwner, Duration lease) {
            claimCalls.incrementAndGet();
            var claimed = new ArrayList<OutboxEvent>();
            while (!events.isEmpty() && claimed.size() < batchSize) {
                OutboxEvent next = events.removeFirst();
                if (topics.contains(next.topic())) {
                    claimed.add(next);
                }
            }
            return Future.succeededFuture(claimed);
        }

        @Override
        public Future<Boolean> markDone(long id, String lockOwner) {
            transitions.add("DONE:" + id + ":" + lockOwner);
            return Future.succeededFuture(markResult);
        }

        @Override
        public Future<Boolean> markFailed(long id, String lockOwner, String error, Duration retryDelay, boolean dead) {
            transitions.add((dead ? "DEAD" : "RETRY") + ":" + id + ":" + lockOwner + ":" + retryDelay + ":" + error);
            return Future.succeededFuture(markResult);
        }

        @Override
        public Future<Integer> releaseLeases(Collection<Long> ids, String lockOwner) {
            List<Long> copy = List.copyOf(ids);
            releasedBatches.add(copy);
            return Future.succeededFuture(copy.size());
        }
    }
}
