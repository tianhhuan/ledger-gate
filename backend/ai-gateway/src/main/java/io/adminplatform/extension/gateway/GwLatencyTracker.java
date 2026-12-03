package io.adminplatform.extension.gateway;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

final class GwLatencyTracker {
    private static final long MAX_AGE_MS = 600_000;
    private static final double ALPHA = 0.25;

    record Sample(double ewmaTtftMs, long sampleCount, long lastUpdatedEpochMs) {}

    private final ConcurrentHashMap<Long, Sample> samples = new ConcurrentHashMap<>();
    private final Clock clock;

    GwLatencyTracker() {
        this(Clock.systemUTC());
    }

    GwLatencyTracker(Clock clock) {
        this.clock = clock;
    }

    void record(long targetId, long ttftMs) {
        if (ttftMs <= 0) return;
        samples.compute(targetId, (id, previous) -> {
            long now = clock.millis();
            return fresh(previous, now)
                    ? new Sample(ALPHA * ttftMs + (1 - ALPHA) * previous.ewmaTtftMs(), previous.sampleCount() + 1, now)
                    : new Sample(ttftMs, 1, now);
        });
    }

    Sample sample(long targetId) {
        var sample = samples.get(targetId);
        return fresh(sample, clock.millis()) ? sample : null;
    }

    private static boolean fresh(Sample sample, long now) {
        return sample != null && now - sample.lastUpdatedEpochMs() <= MAX_AGE_MS;
    }
}
