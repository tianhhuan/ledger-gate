package io.adminplatform.extension.gateway;

import java.time.Clock;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

final class GwKeyCooldownTracker {
    static final String RESET = "gw.key.cooldown.reset";
    private static final long HISTORY_MS = 3_600_000;
    private static final int MODEL_CAPACITY = 20_000;
    record CooldownState(long cooldownUntilEpochMs, int lastErrorCode, int consecutive429s) {}
    record ModelKey(long keyId, String model) {}
    private final Map<Long, CooldownState> states = new HashMap<>();
    private final Map<ModelKey, CooldownState> models = new HashMap<>();
    private long nextCleanup;
    private final Clock clock;
    private final long authCooldownMs;

    GwKeyCooldownTracker() { this(Clock.systemUTC(), 300_000); }
    GwKeyCooldownTracker(Clock clock, long authCooldownMs) {
        this.clock = clock;
        this.authCooldownMs = authCooldownMs;
    }
    static boolean isKeyFailure(int status) { return status == 401 || status == 403 || status == 429; }

    synchronized void recordFailure(long keyId, int status, String retryAfter) {
        recordFailure(keyId, null, new GwUpstreamFailure(GwUpstreamFailure.Scope.KEY, status, "legacy"), retryAfter);
    }

    synchronized void recordFailure(long keyId, String model, GwUpstreamFailure failure, String retryAfter) {
        if (!isKeyFailure(failure.status())) return;
        cleanup();
        if (failure.scope() == GwUpstreamFailure.Scope.MODEL && model != null) {
            var key = new ModelKey(keyId, model);
            // Never evict live restrictions: overflow conservatively promotes to Key scope.
            if (models.containsKey(key) || models.size() < MODEL_CAPACITY) {
                models.put(key, next(models.get(key), failure.status(), retryAfter));
                return;
            }
        }
        states.put(keyId, next(states.get(keyId), failure.status(), retryAfter));
    }

    private CooldownState next(CooldownState previous, int status, String header) {
        long now = clock.millis();
        if (previous != null && now - previous.cooldownUntilEpochMs() >= HISTORY_MS) previous = null;
        int count = status == 429 ? 1 + (previous == null ? 0 : Math.min(previous.consecutive429s(), 3)) : 0;
        long delay = status == 429 ? retryDelay(header, count) : authCooldownMs;
        // A concurrent rate-limit response must not relabel a still-active credential restriction as 429.
        int effectiveStatus = previous != null && isCoolingDown(previous) && previous.lastErrorCode() != 429
                && status == 429 ? previous.lastErrorCode() : status;
        return new CooldownState(Math.max(previous == null ? 0 : previous.cooldownUntilEpochMs(), now + delay),
                effectiveStatus, count);
    }

    private long retryDelay(String header, int count) {
        if (header != null && header.length() <= 128) {
            try {
                long seconds = Long.parseLong(header.trim());
                if (seconds >= 0) return Math.clamp(seconds, 5, 604_800) * 1_000;
            } catch (NumberFormatException ignored) {
                try {
                    long delay = ZonedDateTime.parse(header.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                            .toInstant().toEpochMilli() - clock.millis();
                    if (delay >= 0) return Math.clamp(delay, 5_000, 604_800_000);
                } catch (RuntimeException ignoredDate) { }
            }
        }
        return switch (count) {
            case 1 -> 30_000;
            case 2 -> 60_000;
            case 3 -> 120_000;
            default -> 300_000;
        };
    }

    private void cleanup() {
        if (clock.millis() < nextCleanup) return;
        nextCleanup = clock.millis() + 60_000;
        long cutoff = clock.millis() - HISTORY_MS;
        states.values().removeIf(state -> state.cooldownUntilEpochMs() <= cutoff);
        models.values().removeIf(state -> state.cooldownUntilEpochMs() <= cutoff);
    }

    synchronized long coolingCount() {
        cleanup();
        return states.values().stream().filter(this::isCoolingDown).count();
    }
    synchronized long modelCoolingCount(long keyId) {
        cleanup();
        return models.entrySet().stream().filter(entry -> entry.getKey().keyId() == keyId
                && isCoolingDown(entry.getValue())).count();
    }
    synchronized long modelCoolingCount() {
        cleanup();
        return models.values().stream().filter(this::isCoolingDown).count();
    }
    synchronized boolean isCoolingDown(long keyId) { return isCoolingDown(states.get(keyId)); }
    synchronized boolean isCoolingDown(long keyId, String model) {
        return isCoolingDown(keyId) || isCoolingDown(models.get(new ModelKey(keyId, model)));
    }
    boolean isCoolingDown(CooldownState state) {
        return state != null && state.cooldownUntilEpochMs() > clock.millis();
    }
    synchronized CooldownState snapshotState(long keyId) { cleanup(); return states.get(keyId); }
    synchronized CooldownState modelState(long keyId, String model) {
        cleanup(); return models.get(new ModelKey(keyId, model));
    }
    /** Zero means at least one active restriction is authorization, not rate limiting. */
    synchronized long rateLimitRemaining(long keyId, String model) {
        long until = 0;
        for (var state : new CooldownState[]{states.get(keyId), models.get(new ModelKey(keyId, model))}) {
            if (!isCoolingDown(state)) continue;
            if (state.lastErrorCode() != 429) return 0;
            until = Math.max(until, state.cooldownUntilEpochMs());
        }
        return Math.max(0, until - clock.millis());
    }
    synchronized void recordSuccess(long keyId) { clearExpired(states, keyId); }
    synchronized void recordSuccess(long keyId, String model) {
        clearExpired(states, keyId);
        clearExpired(models, new ModelKey(keyId, model));
    }
    private <K> void clearExpired(Map<K, CooldownState> map, K key) {
        var state = map.get(key);
        if (state != null && !isCoolingDown(state)) map.remove(key);
    }
    /** Administrative reset clears global and every child restriction. */
    synchronized void reset(long keyId) {
        states.remove(keyId);
        models.keySet().removeIf(key -> key.keyId() == keyId);
    }
}
