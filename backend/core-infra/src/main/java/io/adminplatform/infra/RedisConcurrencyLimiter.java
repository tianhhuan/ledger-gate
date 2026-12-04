package io.adminplatform.infra;

import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Generic Redis ZSET-backed concurrency limiter supporting multiple named limit buckets per request.
 */
public final class RedisConcurrencyLimiter {
    private static final Logger LOG = LoggerFactory.getLogger(RedisConcurrencyLimiter.class);
    private static final int PENDING = 0;
    private static final int ACQUIRED = 1;
    private static final int CANCELLED_BEFORE_ACQUIRE = 2;
    private static final int RELEASED = 3;

    private final String acquireScript = LuaScriptLoader.load(
            RedisConcurrencyLimiter.class, "/infra-concurrency-acquire.lua");
    private final String releaseScript = LuaScriptLoader.load(
            RedisConcurrencyLimiter.class, "/infra-concurrency-release.lua");
    private final Redis redis;
    private final long leaseMs;

    public RedisConcurrencyLimiter(Redis redis, long leaseMs) {
        this.redis = Objects.requireNonNull(redis, "redis");
        if (leaseMs <= 0) {
            throw new IllegalArgumentException("Concurrency leaseMs must be positive");
        }
        this.leaseMs = leaseMs;
    }

    public long leaseMs() {
        return leaseMs;
    }

    /**
     * Prepares a lease in PENDING state so callers can attach cancellation/end hooks before acquiring.
     */
    public Lease prepare(List<Bucket> buckets) {
        Objects.requireNonNull(buckets, "buckets");
        List<Bucket> active = new ArrayList<>(buckets.size());
        for (Bucket bucket : buckets) {
            if (bucket != null && bucket.maxConcurrent() > 0
                    && bucket.redisKey() != null && !bucket.redisKey().isBlank()) {
                active.add(bucket);
            }
        }
        return new Lease(List.copyOf(active));
    }

    /**
     * Attempts to acquire all active buckets atomically for the prepared lease.
     */
    public Future<AcquireResult> acquire(Lease lease) {
        Objects.requireNonNull(lease, "lease");
        List<Bucket> buckets = lease.buckets();
        if (buckets.isEmpty()) {
            return lease.markAcquired()
                    ? Future.succeededFuture(new AcquireResult.Acquired(lease))
                    : Future.succeededFuture(new AcquireResult.Cancelled());
        }

        long now = System.currentTimeMillis();
        Request req = Request.cmd(Command.EVAL)
                .arg(acquireScript)
                .arg(buckets.size());
        for (Bucket bucket : buckets) {
            req.arg(bucket.redisKey());
        }
        req.arg(now)
                .arg(now + leaseMs)
                .arg(lease.id())
                .arg(leaseMs + 60_000L);
        for (Bucket bucket : buckets) {
            req.arg(bucket.maxConcurrent());
        }

        return redis.send(req).transform(result -> {
            if (result.failed()) {
                lease.markNotAcquired();
                return Future.succeededFuture(new AcquireResult.Unavailable(result.cause()));
            }
            String outcome = result.result() != null ? result.result().toString() : "";
            if ("OK".equals(outcome)) {
                return lease.markAcquired()
                        ? Future.succeededFuture(new AcquireResult.Acquired(lease))
                        : Future.succeededFuture(new AcquireResult.Cancelled());
            }
            lease.markNotAcquired();
            int bucketIndex = parseBucketIndex(outcome, buckets.size());
            if (bucketIndex >= 1) {
                return Future.succeededFuture(new AcquireResult.Rejected(buckets.get(bucketIndex - 1).name()));
            }
            return Future.succeededFuture(new AcquireResult.Unavailable(
                    new IllegalStateException("Unexpected concurrency limiter outcome: " + outcome)));
        });
    }

    private static int parseBucketIndex(String outcome, int max) {
        try {
            int idx = Integer.parseInt(outcome);
            return idx >= 1 && idx <= max ? idx : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    public record Bucket(String name, String redisKey, int maxConcurrent) {
        public Bucket {
            Objects.requireNonNull(name, "name");
        }
    }

    public sealed interface AcquireResult
            permits AcquireResult.Acquired, AcquireResult.Rejected, AcquireResult.Cancelled, AcquireResult.Unavailable {
        record Acquired(Lease lease) implements AcquireResult {}
        record Rejected(String bucketName) implements AcquireResult {}
        record Cancelled() implements AcquireResult {}
        record Unavailable(Throwable cause) implements AcquireResult {}
    }

    /**
     * Thread-safe state machine tracking a single concurrency lease lifecycle.
     */
    public final class Lease {
        private final AtomicInteger state = new AtomicInteger(PENDING);
        private final String id = UUID.randomUUID().toString();
        private final List<Bucket> buckets;

        private Lease(List<Bucket> buckets) {
            this.buckets = buckets;
        }

        public String id() {
            return id;
        }

        List<Bucket> buckets() {
            return buckets;
        }

        boolean markAcquired() {
            if (state.compareAndSet(PENDING, ACQUIRED)) {
                return true;
            }
            if (state.compareAndSet(CANCELLED_BEFORE_ACQUIRE, RELEASED)) {
                sendRelease();
            }
            return false;
        }

        void markNotAcquired() {
            if (!state.compareAndSet(PENDING, RELEASED)) {
                state.compareAndSet(CANCELLED_BEFORE_ACQUIRE, RELEASED);
            }
        }

        /**
         * Closes or cancels the lease.
         *
         * @return {@code true} if an active acquired lease was transitioned to released by this call.
         */
        public boolean close() {
            if (state.compareAndSet(PENDING, CANCELLED_BEFORE_ACQUIRE)) {
                return false;
            }
            if (state.compareAndSet(ACQUIRED, RELEASED)) {
                sendRelease();
                return true;
            }
            return false;
        }

        private void sendRelease() {
            if (buckets.isEmpty()) {
                return;
            }
            Request req = Request.cmd(Command.EVAL)
                    .arg(releaseScript)
                    .arg(buckets.size());
            for (Bucket bucket : buckets) {
                req.arg(bucket.redisKey());
            }
            req.arg(id);
            redis.send(req)
                    .onFailure(failure -> LOG.warn("Failed to release concurrency lease {}", id, failure));
        }
    }
}
