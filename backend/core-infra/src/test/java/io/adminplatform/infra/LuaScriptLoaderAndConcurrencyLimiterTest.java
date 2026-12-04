package io.adminplatform.infra;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.ResponseType;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class LuaScriptLoaderAndConcurrencyLimiterTest {
    @Test
    void loadsClasspathLuaScriptsAndRejectsMissingOnes() {
        String acquire = LuaScriptLoader.load("/infra-concurrency-acquire.lua");
        String release = LuaScriptLoader.load("/infra-concurrency-release.lua");
        assertTrue(acquire.contains("ZREMRANGEBYSCORE"));
        assertTrue(release.contains("ZREM"));

        assertThrows(IllegalArgumentException.class, () -> LuaScriptLoader.load(" "));
        assertThrows(IllegalStateException.class, () -> LuaScriptLoader.load("/does-not-exist.lua"));
    }

    @Test
    void acquiresAndReleasesNamedBuckets() throws Exception {
        var calls = new AtomicInteger();
        Redis redis = new StubRedis(req -> {
            int n = calls.getAndIncrement();
            return Future.succeededFuture(simple(n == 0 ? "OK" : "OK"));
        });
        var limiter = new RedisConcurrencyLimiter(redis, 5_000);
        var lease = limiter.prepare(List.of(
                new RedisConcurrencyLimiter.Bucket("KEY_LIMIT", "k:1", 2),
                new RedisConcurrencyLimiter.Bucket("PROJECT_LIMIT", "p:1", 5)));

        var outcome = await(limiter.acquire(lease));
        assertInstanceOf(RedisConcurrencyLimiter.AcquireResult.Acquired.class, outcome);
        assertTrue(lease.close());
        assertFalse(lease.close()); // idempotent
        assertEquals(2, calls.get());
    }

    @Test
    void reportsRejectedBucketNameAndUnavailable() throws Exception {
        Redis rejectedRedis = new StubRedis(req -> Future.succeededFuture(simple("2")));
        var limiter = new RedisConcurrencyLimiter(rejectedRedis, 5_000);
        var lease = limiter.prepare(List.of(
                new RedisConcurrencyLimiter.Bucket("KEY_LIMIT", "k:1", 2),
                new RedisConcurrencyLimiter.Bucket("PROJECT_LIMIT", "p:1", 5)));
        var outcome = await(limiter.acquire(lease));
        var rejected = assertInstanceOf(RedisConcurrencyLimiter.AcquireResult.Rejected.class, outcome);
        assertEquals("PROJECT_LIMIT", rejected.bucketName());

        Redis failingRedis = new StubRedis(req -> Future.failedFuture(new RuntimeException("redis down")));
        var failingLimiter = new RedisConcurrencyLimiter(failingRedis, 5_000);
        var failingLease = failingLimiter.prepare(List.of(new RedisConcurrencyLimiter.Bucket("KEY", "k:1", 1)));
        var unavailable = await(failingLimiter.acquire(failingLease));
        assertInstanceOf(RedisConcurrencyLimiter.AcquireResult.Unavailable.class, unavailable);
    }

    @Test
    void releasesOnceWhenCancelledBeforeAcquireCompletes() throws Exception {
        var calls = new AtomicInteger();
        Promise<Response> pendingAcquire = Promise.promise();
        Promise<Void> released = Promise.promise();
        Redis redis = new StubRedis(req -> {
            if (calls.getAndIncrement() == 0) {
                return pendingAcquire.future();
            }
            released.tryComplete();
            return Future.succeededFuture(simple("OK"));
        });

        var limiter = new RedisConcurrencyLimiter(redis, 5_000);
        var lease = limiter.prepare(List.of(new RedisConcurrencyLimiter.Bucket("KEY", "k:1", 1)));
        Future<RedisConcurrencyLimiter.AcquireResult> acquireFuture = limiter.acquire(lease);

        assertFalse(lease.close()); // cancelled while PENDING
        pendingAcquire.complete(simple("OK"));

        var result = await(acquireFuture);
        assertInstanceOf(RedisConcurrencyLimiter.AcquireResult.Cancelled.class, result);
        await(released.future());
        assertEquals(2, calls.get());
    }

    @Test
    void emptyBucketsAcquireImmediatelyWithoutRedisCalls() throws Exception {
        var calls = new AtomicInteger();
        Redis redis = new StubRedis(req -> {
            calls.incrementAndGet();
            return Future.succeededFuture();
        });
        var limiter = new RedisConcurrencyLimiter(redis, 5_000);
        var lease = limiter.prepare(List.of(new RedisConcurrencyLimiter.Bucket("NO_LIMIT", "k:1", 0)));
        var result = await(limiter.acquire(lease));
        assertInstanceOf(RedisConcurrencyLimiter.AcquireResult.Acquired.class, result);
        assertTrue(lease.close());
        assertEquals(0, calls.get());
    }

    private static Response simple(String value) {
        return new Response() {
            @Override public ResponseType type() { return ResponseType.SIMPLE; }
            @Override public String toString() { return value; }
        };
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static final class StubRedis implements Redis {
        private final java.util.function.Function<Request, Future<Response>> handler;

        StubRedis(java.util.function.Function<Request, Future<Response>> handler) {
            this.handler = handler;
        }

        @Override public Future<Response> send(Request request) { return handler.apply(request); }
        @Override public Future<RedisConnection> connect() { throw new UnsupportedOperationException(); }
        @Override public Future<List<Response>> batch(List<Request> commands) { throw new UnsupportedOperationException(); }
        @Override public Future<Void> close() { return Future.succeededFuture(); }
    }
}
