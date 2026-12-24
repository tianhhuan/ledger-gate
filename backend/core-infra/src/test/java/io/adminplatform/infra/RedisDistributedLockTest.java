package io.adminplatform.infra;

import io.vertx.core.Future;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.ResponseType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RedisDistributedLockTest {
    @Test
    void acquiresAndReleasesIdempotently() throws Exception {
        List<String> sent = new ArrayList<>();
        Redis redis = new StubRedis(request -> {
            String cmd = request.command().toString();
            sent.add(cmd);
            if ("SET".equalsIgnoreCase(cmd)) {
                return Future.succeededFuture(simple("OK"));
            }
            return Future.succeededFuture(simple("1"));
        });

        var lock = new RedisDistributedLock(redis);
        Optional<RedisDistributedLock.LockLease> acquired = await(lock.tryAcquire("lock:reconcile", 5000));
        assertTrue(acquired.isPresent());
        RedisDistributedLock.LockLease lease = acquired.get();
        assertEquals("lock:reconcile", lease.key());
        assertFalse(lease.token().isBlank());

        await(lease.release());
        await(lease.release()); // second release must be a no-op
        assertEquals(2, sent.size());
        assertTrue("SET".equalsIgnoreCase(sent.get(0)));
        assertTrue("EVALSHA".equalsIgnoreCase(sent.get(1)));
    }

    @Test
    void returnsEmptyWhenLockAlreadyHeld() throws Exception {
        Redis redis = new StubRedis(request -> Future.succeededFuture(null));
        var lock = new RedisDistributedLock(redis);
        Optional<RedisDistributedLock.LockLease> acquired = await(lock.tryAcquire("lock:busy", 5000));
        assertTrue(acquired.isEmpty());
    }

    @Test
    void validatesArguments() {
        Redis redis = new StubRedis(request -> Future.succeededFuture(null));
        var lock = new RedisDistributedLock(redis);
        assertThrows(IllegalArgumentException.class, () -> lock.tryAcquire("", 1000));
        assertThrows(IllegalArgumentException.class, () -> lock.tryAcquire("k", 0));
        assertThrows(IllegalArgumentException.class, () -> lock.tryAcquire("k", -5));
    }

    private static Response simple(String value) {
        return new Response() {
            @Override public ResponseType type() { return ResponseType.SIMPLE; }
            @Override public String toString() { return value; }
            @Override public byte[] toBytes() { return value.getBytes(StandardCharsets.UTF_8); }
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
