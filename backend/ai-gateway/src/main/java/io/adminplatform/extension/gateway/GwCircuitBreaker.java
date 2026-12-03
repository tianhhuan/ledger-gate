package io.adminplatform.extension.gateway;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

final class GwCircuitBreaker {
    private final ConcurrentHashMap<Long, State> states = new ConcurrentHashMap<>();
    private final int threshold;
    private final long cooldownNanos;

    GwCircuitBreaker(int threshold, long cooldownMs) {
        this.threshold = threshold;
        this.cooldownNanos = TimeUnit.MILLISECONDS.toNanos(cooldownMs);
    }

    long openCount() {
        long now = System.nanoTime();
        return states.values().stream().filter(state -> state.until() - now > 0).count();
    }

    boolean cooling(long target, long now) {
        State state = states.get(target);
        return state != null && state.until() - now > 0;
    }

    boolean tryProbe(long target, long now) {
        State state = states.computeIfPresent(target, (id, old) ->
                old.until() - now <= 0 || old.probing() ? old : new State(old.failures(), old.until(), true, now));
        return state != null && state.probing() && state.probeStart() == now;
    }

    void abandonProbe(long target, long start) {
        states.computeIfPresent(target, (id, old) -> old.probing() && old.probeStart() == start
                ? new State(old.failures(), old.until(), false, 0) : old);
    }

    void success(long target) { states.remove(target); }

    void failure(long target) {
        states.compute(target, (id, old) -> {
            int failures = old == null ? 1 : Math.min(threshold, old.failures() + 1);
            long until = failures >= threshold ? System.nanoTime() + cooldownNanos : System.nanoTime();
            return new State(failures, until, false, 0);
        });
    }

    private record State(int failures, long until, boolean probing, long probeStart) {}
}
