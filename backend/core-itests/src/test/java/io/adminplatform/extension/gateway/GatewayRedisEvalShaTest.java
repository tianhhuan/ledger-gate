package io.adminplatform.extension.gateway;

import io.adminplatform.infra.RedisScript;
import io.adminplatform.infra.RedisScriptExecutor;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.RedisConnection;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.redis.client.ResponseType;
import io.vertx.redis.client.impl.RequestImpl;
import io.vertx.redis.client.impl.types.ErrorType;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.*;

final class GatewayRedisEvalShaTest {

    static Stream<RedisScript> gatewayScripts() {
        return Stream.of(
                GwScripts.PREFLIGHT,
                GwScripts.MEDIA_PREFLIGHT,
                GwScripts.MEDIA_RELEASE,
                GwScripts.CONCURRENCY_ACQUIRE,
                GwScripts.CONCURRENCY_RELEASE,
                GwScripts.USAGE_RECORD,
                GwScripts.UNLOCK);
    }

    @ParameterizedTest
    @MethodSource("gatewayScripts")
    void allGatewayScriptsHaveValid40HexShaAndLoadOnNoScript(RedisScript script) throws Exception {
        assertEquals(40, script.sha1().length());
        assertTrue(script.sha1().matches("[0-9a-f]{40}"));

        var commands = new ArrayList<Command>();
        Set<String> cache = ConcurrentHashMap.newKeySet();
        Redis redis = new Redis() {
            @Override public Future<Response> send(Request request) {
                commands.add(request.command());
                List<byte[]> args = ((RequestImpl) request).getArgs();
                if (request.command() == Command.EVALSHA) {
                    String sha = new String(args.get(0), StandardCharsets.UTF_8);
                    if (!cache.contains(sha)) {
                        return Future.failedFuture(ErrorType.create("NOSCRIPT No matching script. Please use EVAL."));
                    }
                    return Future.succeededFuture(simple("OK"));
                }
                if (request.command() == Command.SCRIPT) {
                    String src = new String(args.get(1), StandardCharsets.UTF_8);
                    assertEquals(script.source(), src);
                    cache.add(script.sha1());
                    return Future.succeededFuture(simple(script.sha1()));
                }
                return Future.failedFuture(new AssertionError("Unexpected command: " + request.command()));
            }
            @Override public Future<RedisConnection> connect() { throw new UnsupportedOperationException(); }
            @Override public Future<List<Response>> batch(List<Request> commands) { throw new UnsupportedOperationException(); }
            @Override public Future<Void> close() { return Future.succeededFuture(); }
        };

        var executor = new RedisScriptExecutor(redis, "gw:");
        assertEquals("OK", await(executor.eval(script, List.of("k1"), "a1")).toString());
        assertEquals("OK", await(executor.eval(script, List.of("k1"), "a1")).toString());
        assertEquals(List.of(Command.EVALSHA, Command.SCRIPT, Command.EVALSHA, Command.EVALSHA), commands);
    }

    @Test void rateLimitBudgetAndUsageServicesUseEvalShaWithExactKeysAndArgs() throws Exception {
        var recorded = new ArrayList<List<String>>();
        Set<String> cache = ConcurrentHashMap.newKeySet();
        Redis redis = new Redis() {
            @Override public Future<Response> send(Request request) {
                List<byte[]> raw = ((RequestImpl) request).getArgs();
                List<String> args = raw.stream().map(b -> new String(b, StandardCharsets.UTF_8)).toList();
                if (request.command() == Command.EVALSHA) {
                    recorded.add(args);
                    if (!cache.contains(args.get(0))) {
                        return Future.failedFuture(ErrorType.create("NOSCRIPT No matching script."));
                    }
                    return Future.succeededFuture(simple("ALLOWED"));
                }
                if (request.command() == Command.SCRIPT) {
                    cache.add(GwScripts.PREFLIGHT.sha1());
                    cache.add(GwScripts.USAGE_RECORD.sha1());
                    return Future.succeededFuture(simple(args.get(1)));
                }
                return Future.failedFuture(new AssertionError("Unexpected command: " + request.command()));
            }
            @Override public Future<RedisConnection> connect() { throw new UnsupportedOperationException(); }
            @Override public Future<List<Response>> batch(List<Request> commands) { throw new UnsupportedOperationException(); }
            @Override public Future<Void> close() { return Future.succeededFuture(); }
        };

        var limits = new GwRateLimitAndBudgetService(redis, "p:");
        var key = new GwConfigSnapshot.Key(7, 3, 1, Set.of(), "ACTIVE", null,
                100, 1000, null, 5000L, 10000L,
                "", false, Set.of(), List.of(), null, null, null);
        Instant now = Instant.ofEpochSecond(1_700_000_040L);
        assertEquals("ALLOWED", await(limits.check(key, "9000", now)));
        assertEquals(GwScripts.PREFLIGHT.sha1(), recorded.getLast().get(0));
        assertEquals("6", recorded.getLast().get(1));
        assertEquals("p:gw:rl:rpm:7:28333334", recorded.getLast().get(2));
        assertEquals("p:gw:frozen:dept:1:202311", recorded.getLast().get(7));
        assertEquals(List.of("100", "1000", "5000", "10000", "9000", "0"), recorded.getLast().subList(8, 14));

        var vertx = Vertx.vertx();
        try {
            var ingestion = new GwUsageIngestionService(vertx, null, redis, "p:", null, 10, 1000, 100);
            var event = new UsageRecordEvent(
                    "req-1", 7L, 1L, 3L, 1L, 1L, "CHAT", "OPENAI", "OPENAI", false,
                    "gpt-4o", "gpt-4o", false, 200, null, 10, 20, 5, 0, 0, false,
                    BigInteger.valueOf(1234), BigInteger.valueOf(500), 10L, 20L, "127.0.0.1", now,
                    1L, "CHAT", 0, 0, "proj", "t1");
            await(ingestion.recordRedis(event));
            assertEquals(GwScripts.USAGE_RECORD.sha1(), recorded.getLast().get(0));
            assertEquals("4", recorded.getLast().get(1));
            assertEquals("p:gw:spend:key:7:202311", recorded.getLast().get(2));
            assertEquals("p:gw:rl:tpm:7:28333334", recorded.getLast().get(5));
            assertEquals(List.of("1234", "35"), recorded.getLast().subList(6, 8));
        } finally {
            await(vertx.close());
        }
    }

    @Test void parityAndRegressionAgainstRealRedisIfConfigured() throws Exception {
        String redisUrl = System.getenv("IT_REDIS_URL");
        Assumptions.assumeTrue(redisUrl != null && !redisUrl.isBlank(), "IT_REDIS_URL not set");

        var vertx = Vertx.vertx();
        var redis = Redis.createClient(vertx, redisUrl);
        String base = "test-issue7-gw:" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + ":";
        String evalPrefix = base + "eval:";
        String shaPrefix = base + "sha:";
        try {
            await(redis.send(Request.cmd(Command.PING)));

            // 1. Verify every gateway script SHA-1 matches Redis SCRIPT LOAD output
            for (RedisScript script : gatewayScripts().toList()) {
                Response loaded = await(redis.send(Request.cmd(Command.SCRIPT).arg("LOAD").arg(script.source())));
                assertEquals(script.sha1(), loaded.toString(), "SHA mismatch for " + script.name());
            }

            // 2. Force cold-start NOSCRIPT and compare EVAL vs EVALSHA outcomes
            await(redis.send(Request.cmd(Command.SCRIPT).arg("FLUSH")));

            Instant now = Instant.ofEpochSecond(1_700_000_040L);
            YearMonth month = YearMonth.of(2023, 11);
            var key = new GwConfigSnapshot.Key(11, 1, 22, Set.of(), "ACTIVE", null,
                    2, 1000, 1, 500L, 1000L,
                    "", false, Set.of(), List.of(), null, null, null);

            // Seed identical initial spend state for EVAL vs EVALSHA
            for (String pfx : List.of(evalPrefix, shaPrefix)) {
                await(redis.send(Request.cmd(Command.SET).arg(pfx + "gw:spend:key:11:202311").arg("100")));
                await(redis.send(Request.cmd(Command.SET).arg(pfx + "gw:spend:key:11:total").arg("100")));
                await(redis.send(Request.cmd(Command.SET).arg(pfx + "gw:spend:dept:22:202311").arg("100")));
                await(redis.send(Request.cmd(Command.SET).arg(pfx + "gw:frozen:dept:22:202311").arg("0")));
            }

            var shaService = new GwRateLimitAndBudgetService(redis, shaPrefix,
                    (k, d, m) -> Future.succeededFuture());

            // Compare check() 3 times (2 ALLOWED, 3rd RPM_EXCEEDED)
            for (int i = 0; i < 3; i++) {
                String evalResult = evalCheckDirectly(redis, evalPrefix, key, "1000", now);
                String shaResult = await(shaService.check(key, "1000", now));
                assertEquals(evalResult, shaResult, "Mismatch on check #" + i);
            }

            // Compare media check + reserve frozen + settle/release
            String evalMedia = evalMediaCheckDirectly(redis, evalPrefix, key, "1000", now);
            String shaMedia = await(shaService.checkMedia(key, "1000", now));
            assertEquals(evalMedia, shaMedia);

            await(shaService.reserveMediaFrozen(22, month, 150));
            assertEquals("150", await(redis.send(Request.cmd(Command.GET).arg(shaPrefix + "gw:frozen:dept:22:202311"))).toString());

            await(shaService.settleOrReleaseMedia(11, 22, month, 150, 80));
            assertEquals("0", await(redis.send(Request.cmd(Command.GET).arg(shaPrefix + "gw:frozen:dept:22:202311"))).toString());
            assertEquals("180", await(redis.send(Request.cmd(Command.GET).arg(shaPrefix + "gw:spend:key:11:202311"))).toString());

            // 3. Usage ingestion idempotency / accumulation after SCRIPT FLUSH
            await(redis.send(Request.cmd(Command.SCRIPT).arg("FLUSH")));
            var ingestion = new GwUsageIngestionService(vertx, null, redis, shaPrefix, null, 10, 1000, 100);
            await(ingestion.recordRedis(new UsageRecordEvent(
                    "r1", 11L, 1L, 22L, 1L, 1L, "CHAT", "OPENAI", "OPENAI", false,
                    "m", "m", false, 200, null, 10, 15, 0, 0, 0, false,
                    BigInteger.valueOf(20), BigInteger.TEN, 1L, 2L, "127.0.0.1", now,
                    1L, "CHAT", 0, 0, "p", "t")));
            assertEquals("200", await(redis.send(Request.cmd(Command.GET).arg(shaPrefix + "gw:spend:key:11:202311"))).toString());
            assertEquals("25", await(redis.send(Request.cmd(Command.GET).arg(shaPrefix + "gw:rl:tpm:11:28333334"))).toString());

            // 4. Concurrency acquire & release (infra-concurrency-acquire.lua args: now, expiresAt, leaseId, pexpireMs, limit1, limit2)
            var scripts = new RedisScriptExecutor(redis, shaPrefix);
            long t = System.currentTimeMillis();
            assertEquals("OK", await(scripts.eval(GwScripts.CONCURRENCY_ACQUIRE,
                    List.of("gw:conc:key:11", ""), Long.toString(t), Long.toString(t + 10_000), "lease-1", "70000", "1", "0")).toString());
            assertEquals("1", await(scripts.eval(GwScripts.CONCURRENCY_ACQUIRE,
                    List.of("gw:conc:key:11", ""), Long.toString(t), Long.toString(t + 10_000), "lease-2", "70000", "1", "0")).toString());
            assertEquals("OK", await(scripts.eval(GwScripts.CONCURRENCY_RELEASE,
                    List.of("gw:conc:key:11", ""), "lease-1")).toString());
            assertEquals("OK", await(scripts.eval(GwScripts.CONCURRENCY_ACQUIRE,
                    List.of("gw:conc:key:11", ""), Long.toString(t), Long.toString(t + 10_000), "lease-2", "70000", "1", "0")).toString());
        } finally {
            deleteByPrefix(redis, base);
            await(redis.close());
            await(vertx.close());
        }
    }

    private static String evalCheckDirectly(Redis redis, String prefix, GwConfigSnapshot.Key key,
                                            String deptLimit, Instant now) throws Exception {
        String minute = key.id() + ":" + Math.floorDiv(now.getEpochSecond(), 60);
        String month = "202311";
        return await(redis.send(Request.cmd(Command.EVAL).arg(GwScripts.PREFLIGHT.source()).arg(6)
                .arg(prefix + "gw:rl:rpm:" + minute)
                .arg(prefix + "gw:rl:tpm:" + minute)
                .arg(prefix + "gw:spend:key:" + key.id() + ":" + month)
                .arg(prefix + "gw:spend:key:" + key.id() + ":total")
                .arg(prefix + "gw:spend:dept:" + key.deptId() + ":" + month)
                .arg(prefix + "gw:frozen:dept:" + key.deptId() + ":" + month)
                .arg(limit(key.rpm())).arg(limit(key.tpm())).arg(limit(key.monthlyQuota()))
                .arg(limit(key.totalQuota())).arg(deptLimit).arg("1"))).toString();
    }

    private static String evalMediaCheckDirectly(Redis redis, String prefix, GwConfigSnapshot.Key key,
                                                 String deptLimit, Instant now) throws Exception {
        String minute = key.id() + ":" + Math.floorDiv(now.getEpochSecond(), 60);
        String month = "202311";
        return await(redis.send(Request.cmd(Command.EVAL).arg(GwScripts.MEDIA_PREFLIGHT.source()).arg(7)
                .arg(prefix + "gw:rl:rpm:" + minute)
                .arg(prefix + "gw:rl:tpm:" + minute)
                .arg(prefix + "gw:spend:key:" + key.id() + ":" + month)
                .arg(prefix + "gw:spend:key:" + key.id() + ":total")
                .arg(prefix + "gw:spend:dept:" + key.deptId() + ":" + month)
                .arg(prefix + "gw:frozen:dept:" + key.deptId() + ":" + month)
                .arg(prefix + "gw:jobs:active:" + key.id())
                .arg(limit(key.rpm())).arg(limit(key.tpm())).arg(limit(key.monthlyQuota()))
                .arg(limit(key.totalQuota())).arg(deptLimit).arg("1")
                .arg(limit(key.maxConcurrentJobs())))).toString();
    }

    private static String limit(Number value) { return value == null ? "-1" : value.toString(); }

    private static Response simple(String value) {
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
