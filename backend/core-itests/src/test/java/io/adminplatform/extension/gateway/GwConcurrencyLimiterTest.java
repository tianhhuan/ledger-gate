package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.ext.web.Router;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.ResponseType;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GwConcurrencyLimiterTest {
    @Test void disconnectBeforeAcquireCompletesReleasesExactlyOnceWithoutExecuting() throws Exception {
        var vertx = Vertx.vertx();
        try {
            Promise<Response> acquire = Promise.promise();
            Promise<Void> acquireSent = Promise.promise();
            Promise<Void> released = Promise.promise();
            Promise<Void> ended = Promise.promise();
            var calls = new AtomicInteger();
            var executed = new AtomicBoolean();
            var redis = new Redis() {
                @Override public Future<Response> send(Request request) {
                    if (calls.getAndIncrement() == 0) {
                        acquireSent.complete();
                        return acquire.future();
                    }
                    released.complete();
                    return Future.succeededFuture();
                }

                @Override public Future<RedisConnection> connect() { throw new UnsupportedOperationException(); }

                @Override public Future<List<Response>> batch(List<Request> commands) { throw new UnsupportedOperationException(); }

                @Override public Future<Void> close() { return Future.succeededFuture(); }
            };
            var registry = new GwMetricsRegistry();
            var limiter = new GwConcurrencyLimiter(redis, "", 1500, registry);
            var key = new GwConfigSnapshot.Key(1, 1, 1, Set.of(), "ACTIVE", null,
                    null, null, null, null, null, "", false, Set.of(), List.of(), 1, null, null);
            var snapshot = new GwConfigSnapshot(YearMonth.now(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
            var router = Router.router(vertx);
            router.post("/lease").handler(ctx -> {
                // RoutingContextImpl invokes end handlers in reverse order; register ended before withSlot so lease.close() runs first.
                ctx.addEndHandler(ignored -> ended.complete());
                limiter.withSlot(ctx, snapshot, key, "", failure -> ctx.fail(failure), () -> executed.set(true));
            });
            var server = await(vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1"));
            try (var client = new Socket("127.0.0.1", server.actualPort())) {
                client.setSoLinger(true, 0);
                client.getOutputStream().write("POST /lease HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                await(acquireSent.future());
            }
            await(ended.future());
            acquire.complete(new Response() {
                @Override public ResponseType type() { return ResponseType.SIMPLE; }
                @Override public String toString() { return "OK"; }
            });
            await(released.future());
            await(server.close());
            assertEquals(2, calls.get());
            assertFalse(executed.get());
            assertEquals(0, registry.concurrencyInflight.sum());
        } finally {
            await(vertx.close());
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
}
