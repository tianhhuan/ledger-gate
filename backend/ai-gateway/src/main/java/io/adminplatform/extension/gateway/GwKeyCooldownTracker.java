package io.adminplatform.extension.gateway;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

final class GwKeyCooldownTracker {
    static final String RESET = "gw.key.cooldown.reset";

    record CooldownState(long cooldownUntilEpochMs, int lastErrorCode, int consecutive429s) {}

    private final ConcurrentHashMap<Long, CooldownState> states = new ConcurrentHashMap<>();
    private final Clock clock;
    private final long authCooldownMs;

    GwKeyCooldownTracker() {
        this(Clock.systemUTC(), 300_000);
    }

    GwKeyCooldownTracker(Clock clock, long authCooldownMs) {
        this.clock = clock;
        this.authCooldownMs = authCooldownMs;
    }

    static boolean isKeyFailure(int status) {
        return status == 401 || status == 403 || status == 429;
    }

    void recordFailure(long providerKeyId, int statusCode, String retryAfterHeader) {
        if (!isKeyFailure(statusCode)) return;
        long now = clock.millis();
        states.compute(providerKeyId, (id, previous) -> {
            int count = statusCode == 429 ? 1 + (previous == null ? 0 : Math.min(previous.consecutive429s(), 3)) : 0;
            long delay = statusCode == 429 ? retryDelay(retryAfterHeader, count) : authCooldownMs;
            long until = previous == null ? now + delay : Math.max(previous.cooldownUntilEpochMs(), now + delay);
            return new CooldownState(until, statusCode, count);
        });
    }

    private static long retryDelay(String header, int count) {
        if (header != null) {
            try {
                long seconds = Long.parseLong(header.trim());
                if (seconds >= 0) return Math.clamp(seconds, 5, 300) * 1_000;
            } catch (NumberFormatException ignored) {
                // Retry-After can also be an HTTP date.
            }
        }
        return switch (count) {
            case 1 -> 30_000;
            case 2 -> 60_000;
            case 3 -> 120_000;
            default -> 300_000;
        };
    }

    long coolingCount() {
        long now = clock.millis();
        return states.values().stream().filter(state -> state.cooldownUntilEpochMs() > now).count();
    }

    boolean isCoolingDown(long providerKeyId) {
        return isCoolingDown(snapshotState(providerKeyId));
    }

    boolean isCoolingDown(CooldownState state) {
        return state != null && state.cooldownUntilEpochMs() > clock.millis();
    }

    CooldownState snapshotState(long providerKeyId) {
        return states.get(providerKeyId);
    }

    void recordSuccess(long providerKeyId) {
        long now = clock.millis();
        states.computeIfPresent(providerKeyId, (id, state) ->
                state.cooldownUntilEpochMs() > now ? state : null);
    }

    void reset(long providerKeyId) {
        states.remove(providerKeyId);
    }
}
