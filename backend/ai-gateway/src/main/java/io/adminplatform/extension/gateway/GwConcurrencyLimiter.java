package io.adminplatform.extension.gateway;

import io.adminplatform.infra.RedisConcurrencyLimiter;
import io.adminplatform.infra.RedisScriptExecutor;
import io.vertx.ext.web.RoutingContext;
import io.vertx.redis.client.Redis;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static io.adminplatform.extension.gateway.GwConfigSnapshot.Key;

final class GwConcurrencyLimiter {
    private static final String BUCKET_KEY = "KEY_LIMIT";
    private static final String BUCKET_PROJECT = "PROJECT_LIMIT";

    private final RedisConcurrencyLimiter limiter;
    private final GwMetricsRegistry metrics;

    GwConcurrencyLimiter(Redis redis, String prefix, long leaseMs, GwMetricsRegistry metrics) {
        this(new RedisScriptExecutor(redis, prefix), leaseMs, metrics);
    }

    GwConcurrencyLimiter(RedisScriptExecutor scripts, long leaseMs, GwMetricsRegistry metrics) {
        if (leaseMs < 1_000 || leaseMs > 3_600_000) {
            throw new IllegalArgumentException("APP_AI_GATEWAY_EXTENSION_CONCURRENCY_LEASE_MS must be in [1000, 3600000]");
        }
        this.limiter = new RedisConcurrencyLimiter(scripts, leaseMs);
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
        List<RedisConcurrencyLimiter.Bucket> buckets = new ArrayList<>(2);
        if (keyLimit > 0) {
            buckets.add(new RedisConcurrencyLimiter.Bucket(BUCKET_KEY, "gw:conc:key:" + key.id(), keyLimit));
        }
        if (projectLimit > 0) {
            buckets.add(new RedisConcurrencyLimiter.Bucket(BUCKET_PROJECT, "gw:conc:proj:" + project.projectCode(), projectLimit));
        }

        RedisConcurrencyLimiter.Lease lease = limiter.prepare(buckets);
        ctx.addEndHandler(ignored -> {
            if (lease.close()) {
                metrics.concurrencyInflight.decrement();
            }
        });

        limiter.acquire(lease).onSuccess(result -> {
            switch (result) {
                case RedisConcurrencyLimiter.AcquireResult.Acquired acquired -> {
                    if (ctx.response().closed() || ctx.response().ended()) {
                        acquired.lease().close();
                        return;
                    }
                    metrics.concurrencyInflight.increment();
                    try {
                        proceed.run();
                    } catch (RuntimeException failure) {
                        if (acquired.lease().close()) {
                            metrics.concurrencyInflight.decrement();
                        }
                        ctx.fail(failure);
                    }
                }
                case RedisConcurrencyLimiter.AcquireResult.Cancelled ignored -> {
                    // Lease already closed/released by endHandler before acquire completed.
                }
                case RedisConcurrencyLimiter.AcquireResult.Rejected rejected -> {
                    if (ctx.response().closed() || ctx.response().ended()) return;
                    ctx.response().putHeader("Retry-After", "1");
                    String code = BUCKET_KEY.equals(rejected.bucketName())
                            ? "KEY_CONCURRENCY_LIMIT" : "PROJECT_CONCURRENCY_LIMIT";
                    reject.accept(new GwProtocolException(429, code, "Gateway concurrency limit exceeded"));
                }
                case RedisConcurrencyLimiter.AcquireResult.Unavailable ignored -> {
                    if (ctx.response().closed() || ctx.response().ended()) return;
                    reject.accept(new GwProtocolException(
                            503, "PREFLIGHT_UNAVAILABLE", "Gateway limits are unavailable"));
                }
            }
        });
    }
}
