package io.adminplatform.extension.gateway;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.*;

final class GwRouteSelector {
    private final GwCircuitBreaker breaker;
    private final GwKeyCooldownTracker cooldowns;
    private final GwLatencyTracker latency;

    GwRouteSelector(GwCircuitBreaker breaker) {
        this(breaker, new GwKeyCooldownTracker(), new GwLatencyTracker());
    }

    GwRouteSelector(GwCircuitBreaker breaker, GwKeyCooldownTracker cooldowns, GwLatencyTracker latency) {
        this.breaker = breaker;
        this.cooldowns = cooldowns;
        this.latency = latency;
    }

    Selection select(List<Target> sorted, Set<Long> attempted, boolean allowProbe) {
        return select(sorted, attempted, Set.of(), allowProbe, RoutingStrategy.PRIORITY_WEIGHT, null);
    }

    Selection select(List<Target> sorted, Set<Long> attemptedTargets, Set<Long> attemptedKeys, boolean allowProbe,
                     RoutingStrategy strategy, GwStickyRouter.StickyBinding binding) {
        long now = System.nanoTime();
        if (binding != null) {
            for (Target target : sorted) {
                if (target.id() != binding.targetId() || attemptedTargets.contains(target.id())
                        || breaker.cooling(target.id(), now)) continue;
                for (ProviderKey key : target.provider().keys()) {
                    if (key.id() == binding.providerKeyId() && available(key, attemptedKeys))
                        return new Selection(target, key, false, now);
                }
            }
        }

        var healthy = new ArrayList<Target>();
        for (Target target : sorted) {
            if (attemptedTargets.contains(target.id()) || breaker.cooling(target.id(), now)) continue;
            if (!healthy.isEmpty() && healthy.getFirst().priority() != target.priority()) break;
            if (target.provider().keys().stream().anyMatch(key -> available(key, attemptedKeys))) healthy.add(target);
        }
        while (!healthy.isEmpty()) {
            Target target = weighted(healthy, strategy);
            ProviderKey key = selectKey(target, attemptedKeys);
            if (key != null) return new Selection(target, key, false, now);
            healthy.remove(target);
        }
        if (allowProbe) {
            for (Target target : sorted) {
                if (attemptedTargets.contains(target.id())) continue;
                ProviderKey key = selectKey(target, attemptedKeys);
                if (key != null && breaker.tryProbe(target.id(), now)) return new Selection(target, key, true, now);
            }
        }
        return null;
    }

    Selection retryKey(Selection previous, Set<Long> attemptedKeys) {
        Target target = previous.target();
        if (!previous.probe() && breaker.cooling(target.id(), System.nanoTime())) return null;
        ProviderKey key = selectKey(target, attemptedKeys);
        return key == null ? null : new Selection(target, key, previous.probe(), previous.selectedAt());
    }

    private boolean available(ProviderKey key, Set<Long> attempted) {
        return !attempted.contains(key.id()) && !cooldowns.isCoolingDown(key.id());
    }

    private ProviderKey selectKey(Target target, Set<Long> attempted) {
        var group = new ArrayList<ProviderKey>();
        long total = 0;
        for (ProviderKey key : target.provider().keys()) {
            if (!group.isEmpty() && key.priority() != group.getFirst().priority()) break;
            if (available(key, attempted)) {
                group.add(key);
                total += key.weight();
            }
        }
        if (group.isEmpty()) return null;
        long draw = ThreadLocalRandom.current().nextLong(total);
        for (ProviderKey key : group) {
            draw -= key.weight();
            if (draw < 0) return key;
        }
        throw new IllegalStateException("Invalid provider key weights");
    }

    private Target weighted(List<Target> group, RoutingStrategy strategy) {
        if (group.size() == 1) return group.getFirst();
        var weights = new double[group.size()];
        var observed = new double[group.size()];
        int sampleCount = 0;
        if (strategy != RoutingStrategy.PRIORITY_WEIGHT) {
            for (int i = 0; i < group.size(); i++) {
                var sample = latency.sample(group.get(i).id());
                if (sample != null) {
                    observed[sampleCount++] = sample.ewmaTtftMs();
                    weights[i] = sample.ewmaTtftMs();
                }
            }
        }
        double median = 0;
        if (sampleCount > 0) {
            java.util.Arrays.sort(observed, 0, sampleCount);
            median = (observed[(sampleCount - 1) / 2] + observed[sampleCount / 2]) / 2;
        }
        double total = 0;
        for (int i = 0; i < weights.length; i++) {
            double divisor = sampleCount == 0 ? 1 : Math.max(weights[i] == 0 ? median : weights[i], 50);
            weights[i] = group.get(i).weight() / divisor;
            total += weights[i];
        }
        double draw = ThreadLocalRandom.current().nextDouble(total);
        for (int i = 0; i < weights.length; i++) {
            draw -= weights[i];
            if (draw < 0) return group.get(i);
        }
        return group.getLast();
    }

    record Selection(Target target, ProviderKey key, boolean probe, long selectedAt) {}
}
