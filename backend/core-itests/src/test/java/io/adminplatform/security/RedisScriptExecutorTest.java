package io.adminplatform.security;

import io.adminplatform.api.AuthCommands.Client;
import io.adminplatform.api.IdentityDirectory.Credentials;
import io.adminplatform.infra.RedisScript;
import io.adminplatform.infra.RedisScriptExecutor;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.ResponseType;
import io.vertx.redis.client.impl.RequestImpl;
import io.vertx.redis.client.impl.types.ErrorType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class RedisScriptExecutorTest {
    private static final RedisScript SAMPLE = RedisScript.of("sample-incr",
            "return redis.call('INCRBY', KEYS[1], ARGV[1])");

    @Test void warmPathUsesEvalShaWithoutSendingScriptText() throws Exception {
        var commands = new ArrayList<Command>();
        var firstArgs = new ArrayList<String>();
        Redis redis = mockRedis(request -> {
            commands.add(request.command());
            if (firstArgs.isEmpty()) {
                for (byte[] arg : ((RequestImpl) request).getArgs()) {
                    firstArgs.add(new String(arg, StandardCharsets.UTF_8));
                }
            }
            return Future.succeededFuture(simpleResponse("42"));
        });
        var executor = new RedisScriptExecutor(redis, "pfx:");
        Response response = await(executor.eval(SAMPLE, List.of("counter", ""), "5"));
        assertEquals("42", response.toString());
        assertEquals(List.of(Command.EVALSHA), commands);
        assertEquals(List.of(SAMPLE.sha1(), "2", "pfx:counter", "", "5"), firstArgs);
    }

    @Test void coldStartNoScriptLoadsScriptAndRetriesOnce() throws Exception {
        var commands = new ArrayList<Command>();
        Set<String> cache = ConcurrentHashMap.newKeySet();
        Redis redis = statefulMockRedis(commands, cache, null);
        var executor = new RedisScriptExecutor(redis, "t:");
        Response response = await(executor.eval(SAMPLE, List.of("k1"), "1"));
        assertEquals("OK", response.toString());
        assertEquals(List.of(Command.EVALSHA, Command.SCRIPT, Command.EVALSHA), commands);
    }

    @Test void concurrentColdStartCoalescesIntoSingleScriptLoad() throws Exception {
        var evalShaCount = new AtomicInteger();
        var scriptLoadCount = new AtomicInteger();
        var loaded = new AtomicReference<>(false);
        Promise<Response> loadGate = Promise.promise();

        Redis redis = mockRedis(request -> {
            if (request.command() == Command.EVALSHA) {
                evalShaCount.incrementAndGet();
                if (!loaded.get()) {
                    return Future.failedFuture(ErrorType.create("NOSCRIPT No matching script. Please use EVAL."));
                }
                return Future.succeededFuture(simpleResponse("1"));
            }
            if (request.command() == Command.SCRIPT) {
                scriptLoadCount.incrementAndGet();
                return loadGate.future();
            }
            return Future.failedFuture(new AssertionError("Unexpected command: " + request.command()));
        });

        var executor = new RedisScriptExecutor(redis, "c:");
        int concurrency = 16;
        List<Future<Response>> calls = new ArrayList<>(concurrency);
        for (int i = 0; i < concurrency; i++) {
            calls.add(executor.eval(SAMPLE, List.of("k" + i), "1"));
        }
        assertEquals(1, scriptLoadCount.get());
        assertEquals(concurrency, evalShaCount.get());

        loaded.set(true);
        loadGate.complete(simpleResponse(SAMPLE.sha1()));

        await(Future.all(calls));
        assertEquals(1, scriptLoadCount.get());
        assertEquals(concurrency * 2, evalShaCount.get());
    }

    @Test void scriptFlushAndConnectionSwitchRecoverViaReload() throws Exception {
        var commands = new ArrayList<Command>();
        Set<String> serverCache = ConcurrentHashMap.newKeySet();
        var activeCache = new AtomicReference<>(serverCache);
        Redis redis = mockRedis(request -> {
            commands.add(request.command());
            List<byte[]> args = ((RequestImpl) request).getArgs();
            if (request.command() == Command.EVALSHA) {
                String sha = new String(args.get(0), StandardCharsets.UTF_8);
                if (!activeCache.get().contains(sha)) {
                    return Future.failedFuture(ErrorType.create("NOSCRIPT No matching script. Please use EVAL."));
                }
                return Future.succeededFuture(simpleResponse("OK"));
            }
            if (request.command() == Command.SCRIPT) {
                String sub = new String(args.get(0), StandardCharsets.UTF_8);
                if ("LOAD".equalsIgnoreCase(sub)) {
                    String src = new String(args.get(1), StandardCharsets.UTF_8);
                    String sha = RedisScript.sha1Hex(src);
                    activeCache.get().add(sha);
                    return Future.succeededFuture(simpleResponse(sha));
                }
            }
            return Future.failedFuture(new AssertionError("Unexpected command: " + request.command()));
        });

        var executor = new RedisScriptExecutor(redis, "r:");
        assertEquals("OK", await(executor.eval(SAMPLE, List.of("k"), "1")).toString());
        assertEquals("OK", await(executor.eval(SAMPLE, List.of("k"), "1")).toString());

        // Simulate SCRIPT FLUSH / Redis restart
        activeCache.get().clear();
        assertEquals("OK", await(executor.eval(SAMPLE, List.of("k"), "1")).toString());

        // Simulate connection switch to another node with empty script cache
        activeCache.set(ConcurrentHashMap.newKeySet());
        assertEquals("OK", await(executor.eval(SAMPLE, List.of("k"), "1")).toString());

        assertEquals(List.of(
                Command.EVALSHA, Command.SCRIPT, Command.EVALSHA,
                Command.EVALSHA,
                Command.EVALSHA, Command.SCRIPT, Command.EVALSHA,
                Command.EVALSHA, Command.SCRIPT, Command.EVALSHA), commands);
    }

    @Test void persistentNoScriptStopsAfterBoundedRetries() {
        var evalShaCount = new AtomicInteger();
        var scriptLoadCount = new AtomicInteger();
        Redis redis = mockRedis(request -> {
            if (request.command() == Command.EVALSHA) {
                evalShaCount.incrementAndGet();
                return Future.failedFuture(ErrorType.create("NOSCRIPT No matching script. Please use EVAL."));
            }
            if (request.command() == Command.SCRIPT) {
                scriptLoadCount.incrementAndGet();
                return Future.succeededFuture(simpleResponse(SAMPLE.sha1()));
            }
            return Future.failedFuture(new AssertionError("Unexpected command"));
        });

        var executor = new RedisScriptExecutor(redis, "", 5_000L, 2);
        var ex = assertThrows(Exception.class, () -> await(executor.eval(SAMPLE, List.of("k"), "1")));
        assertTrue(RedisScriptExecutor.isNoScript(ex));
        assertEquals(3, evalShaCount.get());
        assertEquals(2, scriptLoadCount.get());
    }

    @Test void timeoutAndRuntimeErrorsNeverRetryNonIdempotentScript() {
        var timeoutCalls = new AtomicInteger();
        var vertx = Vertx.vertx();
        try {
            Redis hangingRedis = mockRedis(request -> {
                timeoutCalls.incrementAndGet();
                return Promise.<Response>promise().future();
            });
            var timeoutExec = new RedisScriptExecutor(hangingRedis, "", 50L, 2);
            var timeoutEx = assertThrows(Exception.class,
                    () -> await(timeoutExec.eval(SAMPLE, List.of("k"), "1")));
            assertInstanceOf(TimeoutException.class, timeoutEx.getCause());
            assertEquals(1, timeoutCalls.get());
        } finally {
            vertx.close();
        }

        var errorCalls = new AtomicInteger();
        Redis errorRedis = mockRedis(request -> {
            errorCalls.incrementAndGet();
            return Future.failedFuture(ErrorType.create("ERR Error running script"));
        });
        var errorExec = new RedisScriptExecutor(errorRedis, "", 5_000L, 2);
        var err = assertThrows(Exception.class, () -> await(errorExec.eval(SAMPLE, List.of("k"), "1")));
        assertTrue(err.getMessage().contains("ERR Error running script"));
        assertEquals(1, errorCalls.get());
    }

    @Test void redisStoreStringEvalAndSecurityRegressionAgainstRealRedisIfConfigured() throws Exception {
        String redisUrl = System.getenv("IT_REDIS_URL");
        Assumptions.assumeTrue(redisUrl != null && !redisUrl.isBlank(), "IT_REDIS_URL not set");

        var vertx = Vertx.vertx();
        var redis = Redis.createClient(vertx, redisUrl);
        String prefix = "test-issue7-sec:" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + ":";
        try {
            var store = new RedisStore(redis, prefix);
            await(store.ping());

            // Force cold-start NOSCRIPT path via SCRIPT FLUSH on test Redis, then verify Sessions lifecycle
            await(redis.send(Request.cmd(Command.SCRIPT).arg("FLUSH")));

            var sessions = new Sessions(store, true);
            var creds = new Credentials("u1", "alice", "hash", "v1", true);
            var client = new Client("127.0.0.1", "JUnit");
            var created = await(sessions.create("sid-1", creds, client, "ref-1", 60));
            assertEquals("sid-1", created.sessionId());

            var read = await(sessions.read("sid-1", true));
            assertNotNull(read);
            assertEquals("alice", read.username());

            assertTrue(await(sessions.revoke("sid-1")));
            assertNull(await(sessions.read("sid-1", false)));

            await(sessions.create("sid-2", creds, client, "ref-2", 60));
            await(sessions.revokeUser("u1"));
            assertNull(await(sessions.read("sid-2", false)));

            // Verify RedisStore.eval(String, ...) also uses EVALSHA and recovers after SCRIPT FLUSH
            await(redis.send(Request.cmd(Command.SCRIPT).arg("FLUSH")));
            Response raw = await(store.eval("return redis.call('INCR', KEYS[1])", List.of("raw-counter")));
            assertEquals(1L, raw.toLong());
        } finally {
            deleteByPrefix(redis, prefix);
            await(redis.close());
            await(vertx.close());
        }
    }

    private static Redis statefulMockRedis(List<Command> commands, Set<String> cache, Promise<Void> gate) {
        return mockRedis(request -> {
            commands.add(request.command());
            List<byte[]> args = ((RequestImpl) request).getArgs();
            if (request.command() == Command.EVALSHA) {
                String sha = new String(args.get(0), StandardCharsets.UTF_8);
                if (!cache.contains(sha)) {
                    return Future.failedFuture(ErrorType.create("NOSCRIPT No matching script. Please use EVAL."));
                }
                return Future.succeededFuture(simpleResponse("OK"));
            }
            if (request.command() == Command.SCRIPT) {
                String src = new String(args.get(1), StandardCharsets.UTF_8);
                String sha = RedisScript.sha1Hex(src);
                cache.add(sha);
                if (gate != null) {
                    return gate.future().map(ignored -> simpleResponse(sha));
                }
                return Future.succeededFuture(simpleResponse(sha));
            }
            return Future.failedFuture(new AssertionError("Unexpected command: " + request.command()));
        });
    }

    private static Redis mockRedis(java.util.function.Function<Request, Future<Response>> handler) {
        return new Redis() {
            @Override public Future<Response> send(Request request) { return handler.apply(request); }
            @Override public Future<RedisConnection> connect() { throw new UnsupportedOperationException(); }
            @Override public Future<List<Response>> batch(List<Request> commands) { throw new UnsupportedOperationException(); }
            @Override public Future<Void> close() { return Future.succeededFuture(); }
        };
    }

    private static Response simpleResponse(String value) {
        return new Response() {
            @Override public ResponseType type() { return ResponseType.SIMPLE; }
            @Override public String toString() { return value; }
        };
    }

    private static void deleteByPrefix(Redis redis, String prefix) throws Exception {
        String cursor = "0";
        do {
            Response scan = await(redis.send(Request.cmd(Command.SCAN).arg(cursor).arg("MATCH").arg(prefix + "*").arg("COUNT").arg(200)));
            cursor = scan.get(0).toString();
            Response keys = scan.get(1);
            if (keys.size() > 0) {
                var del = Request.cmd(Command.DEL);
                for (Response key : keys) del.arg(key.toString());
                await(redis.send(del));
            }
        } while (!"0".equals(cursor));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
}
