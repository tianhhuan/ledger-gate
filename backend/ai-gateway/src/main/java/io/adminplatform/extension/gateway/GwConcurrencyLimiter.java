package io.adminplatform.extension.gateway;

import io.vertx.ext.web.RoutingContext;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.LoggerFactory;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.Key;

final class GwConcurrencyLimiter {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(GwConcurrencyLimiter.class);
    private static final int PENDING = 0;
    private static final int ACQUIRED = 1;
    private static final int CANCELLED_BEFORE_ACQUIRE = 2;
    private static final int RELEASED = 3;
    private final String acquireScript = GwRateLimitAndBudgetService.loadScript("/gw-concurrency-acquire.lua");
    private final String releaseScript = GwRateLimitAndBudgetService.loadScript("/gw-concurrency-release.lua");
    private final Redis redis;
    private final String prefix;
    private final long leaseMs;
    private final GwMetricsRegistry metrics;

    GwConcurrencyLimiter(Redis redis, String prefix, long leaseMs, GwMetricsRegistry metrics) {
        if (leaseMs < 1_000 || leaseMs > 3_600_000) {
            throw new IllegalArgumentException("APP_AI_GATEWAY_EXTENSION_CONCURRENCY_LEASE_MS must be in [1000, 3600000]");
        }
        this.redis = redis;
        this.prefix = prefix;
        this.leaseMs = leaseMs;
        this.metrics = metrics;
    }

    void withSlot(RoutingContext ctx, GwConfigSnapshot snapshot, Key key, String projectCode,
                  Consumer<GwProtocolException> reject, Runnable proceed) {
        if (ctx.response().closed() || ctx.response().ended()) return;
        var project = projectCode == null || projectCode.isEmpty() ? null : snapshot.projects().get(projectCode);
        int keyLimit = key.maxConcurrentRequests() == null ? 0 : key.maxConcurrentRequests();
        int projectLimit = project != null && "ACTIVE".equals(project.status()) && project.deptId() == key.deptId()
                && project.maxConcurrentRequests() != null ? project.maxConcurrentRequests() : 0;
        if (keyLimit <= 0 && projectLimit <= 0) {
            proceed.run();
            return;
        }
        String keySet = keyLimit > 0 ? prefix + "gw:conc:key:" + key.id() : "";
        String projectSet = projectLimit > 0 ? prefix + "gw:conc:proj:" + project.projectCode() : "";
        var lease = new Lease(keySet, projectSet);
        ctx.addEndHandler(ignored -> lease.close());

        long now = System.currentTimeMillis();
        redis.send(Request.cmd(Command.EVAL).arg(acquireScript).arg(2).arg(keySet).arg(projectSet)
                .arg(now).arg(now + leaseMs).arg(lease.id).arg(keyLimit).arg(projectLimit).arg(leaseMs + 60_000))
                .onComplete(result -> {
                    String outcome = result.succeeded() && result.result() != null ? result.result().toString() : "";
                    if ("OK".equals(outcome)) {
                        if (ctx.response().closed() || ctx.response().ended()) lease.close();
                        if (lease.acquired()) {
                            try {
                                proceed.run();
                            } catch (RuntimeException failure) {
                                lease.close();
                                ctx.fail(failure);
                            }
                        }
                        return;
                    }
                    if (!lease.state.compareAndSet(PENDING, RELEASED) || ctx.response().closed()
                            || ctx.response().ended()) return;
                    switch (outcome) {
                        case "KEY_LIMIT", "PROJECT_LIMIT" -> {
                            ctx.response().putHeader("Retry-After", "1");
                            String code = "KEY_LIMIT".equals(outcome)
                                    ? "KEY_CONCURRENCY_LIMIT" : "PROJECT_CONCURRENCY_LIMIT";
                            reject.accept(new GwProtocolException(429, code, "Gateway concurrency limit exceeded"));
                        }
                        default -> reject.accept(new GwProtocolException(
                                503, "PREFLIGHT_UNAVAILABLE", "Gateway limits are unavailable"));
                    }
                });
    }

    private final class Lease {
        private final AtomicInteger state = new AtomicInteger(PENDING);
        private final String id = UUID.randomUUID().toString();
        private final String keySet;
        private final String projectSet;

        private Lease(String keySet, String projectSet) {
            this.keySet = keySet;
            this.projectSet = projectSet;
        }

        boolean acquired() {
            metrics.concurrencyInflight.increment();
            if (state.compareAndSet(PENDING, ACQUIRED)) return true;
            metrics.concurrencyInflight.decrement();
            if (state.compareAndSet(CANCELLED_BEFORE_ACQUIRE, RELEASED)) release();
            return false;
        }

        void close() {
            if (state.compareAndSet(PENDING, CANCELLED_BEFORE_ACQUIRE)) return;
            if (state.compareAndSet(ACQUIRED, RELEASED)) {
                metrics.concurrencyInflight.decrement();
                release();
            }
        }

        private void release() {
            redis.send(Request.cmd(Command.EVAL).arg(releaseScript).arg(2).arg(keySet).arg(projectSet).arg(id))
                    .onFailure(failure -> LOG.warn("Failed to release gateway concurrency lease {}", id, failure));
        }
    }
}
