package io.adminplatform.persistence;

import io.adminplatform.api.OutboxEvent;
import io.adminplatform.api.OutboxHandler;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
                1_000L, 20, Duration.ofSeconds(30), "node-test", Clock.fixed(now, ZoneOffset.UTC));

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
                1_000L, 20, Duration.ofSeconds(30), "node-test", Clock.fixed(fixedNow, ZoneOffset.UTC));

        // retryCount=0, maxRetries=3 -> retry #1 at +5s
        store.events.add(new OutboxEvent(10L, "mall.order.close", "order:10",
                new JsonObject(), 0, 3, fixedNow, "trace-10", fixedNow));
        await(dispatcher.pollOnce());

        // retryCount=1, maxRetries=3 -> retry #2 at +10s
        store.events.add(new OutboxEvent(10L, "mall.order.close", "order:10",
                new JsonObject(), 1, 3, fixedNow, "trace-10", fixedNow));
        await(dispatcher.pollOnce());

        // retryCount=2, maxRetries=3 -> reaches maxRetries (3) -> DEAD
        store.events.add(new OutboxEvent(10L, "mall.order.close", "order:10",
                new JsonObject(), 2, 3, fixedNow, "trace-10", fixedNow));
        await(dispatcher.pollOnce());

        assertEquals(List.of(
                "RETRY:10:node-test:" + fixedNow.plusSeconds(5) + ":downstream timeout",
                "RETRY:10:node-test:" + fixedNow.plusSeconds(10) + ":downstream timeout",
                "DEAD:10:node-test:null:downstream timeout"
        ), store.transitions);

        assertEquals(Duration.ofSeconds(5), OutboxDispatcher.backoffDelay(0));
        assertEquals(Duration.ofSeconds(10), OutboxDispatcher.backoffDelay(1));
        assertEquals(Duration.ofSeconds(20), OutboxDispatcher.backoffDelay(2));
        assertEquals(Duration.ofMinutes(30), OutboxDispatcher.backoffDelay(9));
        assertEquals(Duration.ofMinutes(30), OutboxDispatcher.backoffDelay(20));
    }

    @Test
    void skipsPollingWhenNoHandlersAreRegistered() throws Exception {
        var store = new InMemoryOutboxStore();
        Instant fixedNow = Instant.parse("2026-12-04T01:00:00Z");
        var dispatcher = new OutboxDispatcher(vertx, store, Map.of(),
                50L, 20, Duration.ofSeconds(30), "node-test", Clock.fixed(fixedNow, ZoneOffset.UTC));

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
                5_000L, 20, Duration.ofSeconds(30), "node-test", Clock.fixed(fixedNow, ZoneOffset.UTC));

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

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static final class InMemoryOutboxStore implements OutboxStore {
        final List<OutboxEvent> events = new ArrayList<>();
        final List<String> transitions = new ArrayList<>();
        final AtomicInteger claimCalls = new AtomicInteger(0);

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
        public Future<Void> markDone(long id, String lockOwner) {
            transitions.add("DONE:" + id + ":" + lockOwner);
            return Future.succeededFuture();
        }

        @Override
        public Future<Void> markFailed(long id, String lockOwner, String error, Instant nextAvailableAt, boolean dead) {
            transitions.add((dead ? "DEAD" : "RETRY") + ":" + id + ":" + lockOwner + ":" + nextAvailableAt + ":" + error);
            return Future.succeededFuture();
        }
    }
}
