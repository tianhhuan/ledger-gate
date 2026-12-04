package io.adminplatform.infra;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class BizIdGeneratorTest {
    @Test
    void generatesStructuredMonotonicIdsEvenAcrossSequenceRolloverAndClockRollback() {
        AtomicLong nowMs = new AtomicLong(Instant.parse("2026-12-04T01:02:03.456Z").toEpochMilli());
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
            @Override public long millis() { return nowMs.get(); }
        };

        var gen = new BizIdGenerator("N01", mutableClock);
        assertEquals("N01", gen.nodeId());

        // Generate 50,000 IDs within the exact same millisecond (forces sequence overflow -> logical ms advance)
        String prev = null;
        for (int i = 0; i < 50_000; i++) {
            String id = gen.nextId("ORD");
            assertTrue(id.matches("^ORD\\d{17}N01\\d{5}$"), "Unexpected format: " + id);
            if (prev != null) {
                assertTrue(id.compareTo(prev) > 0, "Expected strictly monotonic IDs: " + prev + " < " + id);
            }
            prev = id;
        }

        // Simulate a 10-second NTP clock rollback
        nowMs.addAndGet(-10_000L);
        String afterRollback = gen.nextId("ORD");
        assertTrue(afterRollback.compareTo(prev) > 0, "Monotonicity must survive clock rollback");
    }

    @Test
    void generatesUniqueNonSequentialIdsConcurrently() throws Exception {
        var gen = new BizIdGenerator();
        assertEquals(4, gen.nodeId().length());

        int threads = 8;
        int perThread = 2_000;
        Set<String> all = ConcurrentHashMap.newKeySet();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                tasks.add(() -> {
                    String prev = null;
                    for (int i = 0; i < perThread; i++) {
                        String id = gen.nextId("PAY");
                        assertTrue(all.add(id), "Duplicate ID: " + id);
                        if (prev != null) {
                            assertTrue(id.compareTo(prev) > 0);
                        }
                        prev = id;
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        }
        assertEquals(threads * perThread, all.size());
    }

    @Test
    void randomizesStepsSoVolumeIsNotTriviallyPredictable() {
        Clock fixed = Clock.fixed(Instant.parse("2026-12-04T00:00:00.000Z"), ZoneOffset.UTC);
        var gen = new BizIdGenerator("n1", fixed);
        Set<Integer> deltas = new HashSet<>();
        int prevSeq = Integer.parseInt(gen.nextId("TX").substring(21));
        for (int i = 0; i < 50; i++) {
            int seq = Integer.parseInt(gen.nextId("TX").substring(21));
            deltas.add(seq - prevSeq);
            prevSeq = seq;
        }
        assertTrue(deltas.size() > 1, "Expected variable random step increments across IDs");
    }

    @Test
    void validatesPrefixAndNodeId() {
        assertThrows(IllegalArgumentException.class, () -> new BizIdGenerator("bad-node!"));
        assertThrows(IllegalArgumentException.class, () -> new BizIdGenerator(""));
        var gen = new BizIdGenerator("01");
        assertThrows(IllegalArgumentException.class, () -> gen.nextId(""));
        assertThrows(IllegalArgumentException.class, () -> gen.nextId("bad:prefix"));
        assertThrows(IllegalArgumentException.class, () -> gen.nextId("A".repeat(17)));
    }
}
