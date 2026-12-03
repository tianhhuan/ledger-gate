package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.gateway.GwCryptoService;
import io.adminplatform.extension.gateway.GwLedgerBridge;
import io.adminplatform.extension.gateway.VirtualKeyCodec;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.ledger.core.LedgerFacade;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class GatewayConcurrencyMetricsHttpTest {
    private static final String MASTER = TestEnvironment.randomGatewayMasterKey();
    private static final String METRICS_TOKEN = "g83-test-metrics-token";
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String INBOUND_TRACE = "00-" + TRACE_ID + "-00f067aa0ba902b7-00";
    private static final String UPSTREAM_TRACE = "00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-bbbbbbbbbbbbbbbb-01";
    private static final String CHAT = "/v1/chat/completions";
    private static final String API = "/api/v1/gw";
    private static final String KEY = "sk-hub-g83-key";
    private static final String PROJECT_FIRST = "sk-hub-g83-project-first";
    private static final String PROJECT_SECOND = "sk-hub-g83-project-second";
    private static final String BOTH_LIMITS = "sk-hub-g83-both-limits";
    private static final String UNLIMITED = "sk-hub-g83-unlimited";
    private static final String CHAT_BODY = """
            {"model":"g83-chat","messages":[{"role":"user","content":"hello"}]}
            """;
    private static final String VIDEO_BODY = """
            {"model":"g83-video","prompt":"hello","seconds":"2","size":"720p"}
            """;
    private static final String SSE_CHUNK = "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n";
    @TempDir static Path artifacts;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final Map<String, MultiMap> received = new ConcurrentHashMap<>();
    private final Map<String, Promise<Void>> held = new ConcurrentHashMap<>();
    private TestEnvironment env;
    private Pool appPool;
    private Redis appRedis;
    private LedgerFacade ledger;
    private HttpServer upstream;
    private String admin;
    private String primary = KEY;
    private long keyId;
    private long bothLimitsId;
    private long unlimitedId;

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        sql("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");
        upstream = await(env.vertx.createHttpServer().requestHandler(this::upstream).listen(0, "127.0.0.1"));
        var encrypted = new GwCryptoService(MASTER).encrypt("mock-g83-upstream");
        long provider = insert("""
                INSERT INTO gw_provider (name,protocol,base_url,api_key_ciphertext,api_key_iv,api_key_masked,
                    default_headers_json,created_at,updated_at)
                VALUES ('g83','OPENAI',?,?,?,'***',JSON_OBJECT('traceparent','forged','X-Request-Id','forged'),
                    UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, "http://127.0.0.1:" + upstream.actualPort(), encrypted.ciphertext(), encrypted.iv());
        long chatRoute = insert("""
                INSERT INTO gw_model_route (model_code,display_name,route_type,pricing_mode,input_price_nano_usd,
                    output_price_nano_usd,created_at,updated_at)
                VALUES ('g83-chat','G8-3 Chat','CHAT','TOKEN',1000000,2000000,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
        long videoRoute = insert("""
                INSERT INTO gw_model_route (model_code,display_name,route_type,pricing_mode,pricing_config_json,created_at,updated_at)
                VALUES ('g83-video','G8-3 Video','VIDEO','PER_VIDEO_SECOND',JSON_OBJECT('unitPriceNanoUsd','1000'),
                    UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
        for (long route : new long[]{chatRoute, videoRoute}) {
            sql("""
                INSERT INTO gw_route_target (route_id,provider_id,upstream_model,created_at,updated_at)
                VALUES (?,?,'g83-upstream',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, route, provider);
        }
        sql("""
                INSERT INTO gw_project (project_code,dept_id,name,status,max_concurrent_requests,created_at,updated_at)
                VALUES ('g83-project',1,'G8-3 Project','ACTIVE',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
        keyId = createKey(KEY, "", 1);
        createKey(PROJECT_FIRST, "g83-project", null);
        createKey(PROJECT_SECOND, "g83-project", null);
        bothLimitsId = createKey(BOTH_LIMITS, "g83-project", 1);
        unlimitedId = createKey(UNLIMITED, "", null);

        var capture = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appPool = context.getService(Pool.class).orElseThrow();
                appRedis = context.getService(Redis.class).orElseThrow();
                ledger = context.getService(LedgerFacade.class).orElseThrow();
            }
        };
        var flags = Map.of("APP_LEDGER_EXTENSION_ENABLED", "true", "APP_AI_GATEWAY_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER, "APP_AI_GATEWAY_EXTENSION_METRICS_TOKEN", METRICS_TOKEN,
                "APP_AI_GATEWAY_EXTENSION_CONCURRENCY_LEASE_MS", "1500",
                "APP_AI_GATEWAY_EXTENSION_MEDIA_POLL_INTERVAL_MS", "60000",
                "APP_AI_GATEWAY_EXTENSION_INGESTION_FLUSH_INTERVAL_MS", "100", "HTTP_INSTANCES", "1");
        env.application = await(Main.start(env.config(env.port, false, flags),
                java.util.List.of(new LedgerAdminExtension(), new AiGatewayExtension(), capture)));
        await(new GwLedgerBridge(ledger).grantDept(1, YearMonth.now(ZoneOffset.UTC), 1_000_000_000L, "g83-budget"));
        await(env.redis.send(Request.cmd(Command.INCR).arg(env.prefix + "gw:epoch")));
        var login = send(request("/api/v1/auth/login", null, new JsonObject().put("username", "admin")
                .put("password", env.seedPassword).encode()));
        assertStatus(201, login);
        admin = new JsonObject(login.body()).getString("accessToken");
        eventually(() -> send(chat(KEY, "warmup")).statusCode() == 200);
    }

    @AfterAll void stop() throws Exception {
        try {
            if (upstream != null) await(upstream.close());
        } finally {
            if (env != null) env.close();
        }
    }

    @Test @Order(1) void keyLimitRecoversAndIsSharedByRotatedCredentials() throws Exception {
        String before = metrics();
        try (var gate = hold("key-held")) {
            var first = http.sendAsync(chat(KEY, "key-held").build(), HttpResponse.BodyHandlers.ofString());
            awaitUpstream("key-held");
            assertEquals(1, cardinality(keySet(keyId)));
            assertConcurrencyError("KEY_CONCURRENCY_LIMIT", send(chat(KEY, "key-rejected")));
            var anthropic = send(request("/v1/messages", KEY, CHAT_BODY));
            assertConcurrencyError("KEY_CONCURRENCY_LIMIT", anthropic);
            assertEquals("rate_limit_error", new JsonObject(anthropic.body()).getJsonObject("error").getString("type"));
            var gemini = send(request("/v1beta/models/g83-chat:generateContent", KEY, "{}"));
            assertStatus(429, gemini);
            assertEquals("1", header(gemini, "Retry-After"));
            var details = new JsonObject(gemini.body()).getJsonObject("error").getJsonArray("details");
            assertEquals("KEY_CONCURRENCY_LIMIT", details.getJsonObject(0).getString("reason"));
            assertStatus(200, send(request("/v1/models", KEY, null)));
            gate.release();
            assertStatus(200, first.get(5, TimeUnit.SECONDS));
        }
        assertStatus(200, send(chat(KEY, "key-recovered")));

        var rotation = send(request(API + "/keys/" + keyId + "/rotate", admin, "{\"gracePeriodSeconds\":300}"));
        assertStatus(200, rotation);
        primary = new JsonObject(rotation.body()).getString("plaintextKey");
        try (var gate = hold("primary-held")) {
            var first = http.sendAsync(chat(primary, "primary-held").build(), HttpResponse.BodyHandlers.ofString());
            awaitUpstream("primary-held");
            assertConcurrencyError("KEY_CONCURRENCY_LIMIT", send(chat(KEY, "secondary-rejected")));
            gate.release();
            assertStatus(200, first.get(5, TimeUnit.SECONDS));
        }
        assertStatus(200, send(chat(KEY, "secondary-recovered")));
        String after = metrics();
        assertDelta(before, after, "auth_requests_total{key_slot=\"primary\"}", 7);
        assertDelta(before, after, "auth_requests_total{key_slot=\"secondary\"}", 2);
        assertDelta(before, after, "policy_rejections_total{reason=\"concurrency_key\"}", 4);
        assertDelta(before, after, "requests_total{route_type=\"chat\",protocol=\"openai\",status_class=\"2xx\"}", 4);
        assertDelta(before, after, "request_duration_seconds_count", 9);
        assertEquals(0, metric(after, "concurrency_inflight"));
    }

    @Test @Order(2) void projectLimitAcrossKeysAndRejectionLeavesNoPartialLease() throws Exception {
        String before = metrics();
        try (var gate = hold("project-held")) {
            var first = http.sendAsync(chat(PROJECT_FIRST, "project-held").build(), HttpResponse.BodyHandlers.ofString());
            awaitUpstream("project-held");
            assertEquals(1, cardinality("gw:conc:proj:g83-project"));
            assertConcurrencyError("PROJECT_CONCURRENCY_LIMIT", send(chat(PROJECT_SECOND, "project-rejected")));
            assertConcurrencyError("PROJECT_CONCURRENCY_LIMIT", send(chat(BOTH_LIMITS, "both-rejected")));
            assertEquals(0, cardinality(keySet(bothLimitsId)));
            gate.release();
            assertStatus(200, first.get(5, TimeUnit.SECONDS));
        }
        assertStatus(200, send(chat(PROJECT_SECOND, "project-recovered")));
        assertDelta(before, metrics(), "policy_rejections_total{reason=\"concurrency_project\"}", 2);
        assertEquals(0, cardinality("gw:conc:proj:g83-project"));
    }

    @Test @Order(3) void disconnectReleasesSseLeaseAndRecords499() throws Exception {
        String before = metrics();
        try (var gate = hold("sse-disconnect")) {
            var req = request(CHAT, primary, new JsonObject(CHAT_BODY).put("stream", true).encode())
                    .header("X-Request-Id", "sse-disconnect").build();
            var streaming = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, streaming.statusCode());
            try (var stream = streaming.body()) {
                assertEquals(SSE_CHUNK, new String(stream.readNBytes(SSE_CHUNK.length()), java.nio.charset.StandardCharsets.UTF_8));
                assertEquals(1, cardinality(keySet(keyId)));
                assertEquals(1, metric(metrics(), "concurrency_inflight"));
            }
            eventually(() -> cardinality(keySet(keyId)) == 0);
            String after = metrics();
            assertEquals(0, metric(after, "concurrency_inflight"));
            assertDelta(before, after, "requests_total{route_type=\"chat\",protocol=\"openai\",status_class=\"499\"}", 1);
            assertDelta(before, after, "ttft_seconds_count", 1);
            assertStatus(200, send(chat(primary, "after-sse")));
        }
    }

    @Test @Order(4) void expiresAbandonedLeaseAndSkipsRedisSlotsForUnlimitedKeys() throws Exception {
        long expires = System.currentTimeMillis() + 1500;
        await(env.redis.send(Request.cmd(Command.ZADD).arg(env.prefix + keySet(keyId)).arg(expires).arg("zombie")));
        assertConcurrencyError("KEY_CONCURRENCY_LIMIT", send(chat(primary, "zombie-blocked")));
        try (var gate = hold("unlimited-held")) {
            var first = http.sendAsync(chat(UNLIMITED, "unlimited-held").build(), HttpResponse.BodyHandlers.ofString());
            awaitUpstream("unlimited-held");
            assertEquals(0, cardinality(keySet(unlimitedId)));
            assertEquals(0, metric(metrics(), "concurrency_inflight"));
            assertStatus(200, send(chat(UNLIMITED, "unlimited-overlap")));
            gate.release();
            assertStatus(200, first.get(5, TimeUnit.SECONDS));
        }
        Thread.sleep(Math.max(0, expires - System.currentTimeMillis() + 20));
        assertEquals(1, cardinality(keySet(keyId)));
        assertStatus(200, send(chat(primary, "expired-zombie")));
        assertEquals(0, cardinality(keySet(keyId)));

        String brokenKey = env.prefix + keySet(keyId);
        await(env.redis.send(Request.cmd(Command.SET).arg(brokenKey).arg("invalid-zset")));
        try {
            var unavailable = send(chat(primary, "acquire-error"));
            assertStatus(503, unavailable);
            assertEquals("PREFLIGHT_UNAVAILABLE", new JsonObject(unavailable.body()).getJsonObject("error").getString("code"));
        } finally {
            await(env.redis.send(Request.cmd(Command.DEL).arg(brokenKey)));
        }
        assertStatus(200, send(chat(primary, "after-acquire-error")));
    }

    @Test @Order(5) void forwardsTraceForFastAndCrossProtocolAndPersistsSafeRequestId() throws Exception {
        String longId = "x".repeat(100);
        var fast = send(chat(primary, longId).header("TraceParent", INBOUND_TRACE));
        assertStatus(200, fast);
        assertForwardedTrace(fast, longId);
        eventually(() -> sql("SELECT id FROM gw_usage_log WHERE trace_id=?", TRACE_ID).size() == 1);
        var usage = sql("SELECT request_id, trace_id FROM gw_usage_log WHERE trace_id=?", TRACE_ID).iterator().next();
        String storedId = usage.getString("request_id");
        assertEquals(storedId, UUID.fromString(storedId).toString());
        assertEquals(TRACE_ID, usage.getString("trace_id"));
        var logs = send(request(API + "/usage-logs", admin, null));
        assertStatus(200, logs);
        assertTrue(new JsonObject(logs.body()).getJsonArray("items").stream().map(JsonObject.class::cast)
                .anyMatch(row -> storedId.equals(row.getString("requestId")) && TRACE_ID.equals(row.getString("traceId"))));

        var cross = send(request("/v1/messages", primary, new JsonObject(CHAT_BODY).put("max_tokens", 10).encode())
                .header("X-Request-Id", "cross-trace").header("traceparent", INBOUND_TRACE));
        assertStatus(200, cross);
        assertForwardedTrace(cross, "cross-trace");

        var generated = send(request(CHAT, primary, CHAT_BODY));
        assertStatus(200, generated);
        String generatedId = header(generated, "X-Request-Id");
        assertEquals(generatedId, received.get(generatedId).get("X-Request-Id"));
        assertTrue(header(generated, "traceparent").matches("00-[0-9a-f]{32}-[0-9a-f]{16}-01"));
        assertEquals(header(generated, "traceparent"), received.get(generatedId).get("traceparent"));
    }

    @Test @Order(6) void mediaSubmissionPersistsTraceAndReleasesOnlyHttpSlot() throws Exception {
        String requestId = "m".repeat(100);
        try (var gate = hold(requestId)) {
            var pending = http.sendAsync(request("/v1/videos", primary, VIDEO_BODY).header("X-Request-Id", requestId)
                    .header("TraceParent", INBOUND_TRACE).build(), HttpResponse.BodyHandlers.ofString());
            awaitUpstream(requestId);
            assertEquals(1, cardinality(keySet(keyId)));
            assertConcurrencyError("KEY_CONCURRENCY_LIMIT", send(chat(primary, "blocked-by-media")));
            gate.release();
            var media = pending.get(5, TimeUnit.SECONDS);
            assertStatus(200, media);
            assertForwardedTrace(media, requestId);
            String jobId = new JsonObject(media.body()).getString("id");
            var row = sql("SELECT request_id, trace_id FROM gw_media_job WHERE job_id=?", jobId).iterator().next();
            assertEquals(row.getString("request_id"), UUID.fromString(row.getString("request_id")).toString());
            assertEquals(TRACE_ID, row.getString("trace_id"));
            assertEquals(0, cardinality(keySet(keyId)));
            assertEquals(1, await(env.redis.send(Request.cmd(Command.GET).arg(env.prefix + "gw:jobs:active:" + keyId))).toInteger());
            assertStatus(200, send(request("/v1/videos/" + jobId, primary, null)));
            assertStatus(200, send(chat(primary, "after-media")));
        }
    }

    @Test @Order(7) void metricsAuthenticatesAndRendersWithMysqlAndRedisClosed() throws Exception {
        for (String token : new String[]{null, "wrong"}) {
            var denied = send(request("/metrics", token, null));
            assertStatus(401, denied);
            assertEquals("Bearer", header(denied, "WWW-Authenticate"));
            assertEquals("no-store", header(denied, "Cache-Control"));
            assertFalse(denied.body().contains(METRICS_TOKEN));
        }
        var enabled = send(request("/metrics", METRICS_TOKEN, null));
        assertStatus(200, enabled);
        assertEquals("text/plain; version=0.0.4; charset=utf-8", header(enabled, "Content-Type"));
        assertEquals("no-store", header(enabled, "Cache-Control"));
        assertMetricFamilies(enabled.body());
        long epoch = await(env.redis.send(Request.cmd(Command.GET).arg(env.prefix + "gw:epoch"))).toLong();
        assertTrue(epoch > 0);
        assertEquals(epoch, metric(enabled.body(), "snapshot_epoch"));
        assertTrue(metric(enabled.body(), "snapshot_last_loaded_timestamp_seconds") > 0);
        assertTrue(metric(enabled.body(), "request_duration_seconds_count") > 0);
        assertEquals(-1, metric(enabled.body(), "reconcile_last_status"));

        await(appPool.close());
        await(appRedis.close());
        String closed = metrics();
        assertMetricFamilies(closed);
        assertEquals(metric(enabled.body(), "snapshot_epoch"), metric(closed, "snapshot_epoch"));
        assertEquals(metric(enabled.body(), "request_duration_seconds_count"), metric(closed, "request_duration_seconds_count"));
    }

    private static void assertMetricFamilies(String metrics) {
        for (String name : new String[]{"requests_total", "auth_requests_total", "policy_rejections_total",
                "concurrency_inflight", "request_duration_seconds", "ttft_seconds", "upstream_circuit_open",
                "upstream_keys_cooling", "snapshot_epoch", "snapshot_last_loaded_timestamp_seconds",
                "ingestion_queue_size", "reconcile_last_status", "reconcile_last_run_timestamp_seconds"}) {
            assertTrue(metrics.contains("# TYPE eladmin_gw_" + name + " "), name);
        }
        assertFalse(metrics.matches("(?s).*\\b(key_id|user_id|project_code|model_code|client_ip|request_id|trace_id)=.*"));
    }

    private void assertForwardedTrace(HttpResponse<?> response, String requestId) {
        String trace = header(response, "traceparent");
        assertTrue(trace.matches("00-" + TRACE_ID + "-[0-9a-f]{16}-00"), trace);
        assertNotEquals(INBOUND_TRACE, trace);
        assertNotEquals(UPSTREAM_TRACE, trace);
        assertEquals(trace, received.get(requestId).get("traceparent"));
        assertEquals(requestId, received.get(requestId).get("X-Request-Id"));
        assertEquals(requestId, header(response, "X-Request-Id"));
    }

    private void upstream(HttpServerRequest request) {
        request.body().onSuccess(body -> {
            String id = request.getHeader("X-Request-Id");
            received.put(id, MultiMap.caseInsensitiveMultiMap().addAll(request.headers()));
            var response = request.response().putHeader("traceparent", UPSTREAM_TRACE).putHeader("X-Request-Id", "forged");
            Runnable finish;
            if ("/v1/videos".equals(request.path())) {
                finish = () -> response.putHeader("Content-Type", "application/json").end("{\"id\":\"g83-upstream-job\"}");
            } else if (body.toJsonObject().getBoolean("stream", false)) {
                response.setChunked(true).putHeader("Content-Type", "text/event-stream").write(SSE_CHUNK);
                finish = () -> response.end("data: [DONE]\n\n");
            } else {
                finish = () -> response.putHeader("Content-Type", "application/json").end("""
                        {"id":"chat-g83","object":"chat.completion","model":"g83-upstream",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":7,"completion_tokens":2,"total_tokens":9}}
                        """);
            }
            var gate = held.get(id);
            if (gate == null) finish.run();
            else gate.future().onSuccess(ignored -> env.vertx.runOnContext(tick -> {
                if (!response.closed()) finish.run();
            }));
        });
    }

    private Gate hold(String id) {
        Promise<Void> promise = Promise.promise();
        held.put(id, promise);
        return new Gate(promise);
    }

    private record Gate(Promise<Void> promise) implements AutoCloseable {
        void release() { promise.tryComplete(); }
        @Override public void close() { release(); }
    }

    private void awaitUpstream(String requestId) throws Exception {
        eventually(() -> received.containsKey(requestId));
    }

    private long createKey(String plaintext, String project, Integer limit) throws Exception {
        return insert("""
                INSERT INTO gw_virtual_key (key_hash,key_prefix,name,key_type,owner_user_id,dept_id,project_code,
                    allowed_models_json,rpm_limit,tpm_limit,max_concurrent_requests,created_at,updated_at)
                VALUES (?,?,?,'SERVICE',1,1,?,JSON_ARRAY(),NULL,NULL,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, VirtualKeyCodec.sha256(plaintext), plaintext.substring(0, 10), plaintext, project, limit);
    }

    private HttpRequest.Builder request(String path, String token, String body) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path)).timeout(Duration.ofSeconds(8));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        return body == null ? builder.GET() : builder.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private HttpRequest.Builder chat(String key, String id) {
        return request(CHAT, key, CHAT_BODY).header("X-Request-Id", id);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String metrics() throws Exception {
        var response = send(request("/metrics", METRICS_TOKEN, null));
        assertStatus(200, response);
        return response.body();
    }

    private static long metric(String text, String sample) {
        String prefix = "eladmin_gw_" + sample + " ";
        return text.lines().filter(line -> line.startsWith(prefix)).findFirst()
                .map(line -> Long.parseLong(line.substring(prefix.length()))).orElseThrow();
    }

    private static void assertDelta(String before, String after, String sample, long delta) {
        assertEquals(delta, metric(after, sample) - metric(before, sample), sample);
    }

    private static void assertConcurrencyError(String code, HttpResponse<String> response) {
        assertStatus(429, response);
        assertEquals("1", header(response, "Retry-After"));
        assertEquals(code, new JsonObject(response.body()).getJsonObject("error").getString("code"));
    }

    private static void assertStatus(int status, HttpResponse<String> response) {
        assertEquals(status, response.statusCode(), response::body);
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElseThrow();
    }

    private static String keySet(long id) { return "gw:conc:key:" + id; }

    private int cardinality(String key) throws Exception {
        return await(env.redis.send(Request.cmd(Command.ZCARD).arg(env.prefix + key))).toInteger();
    }

    private long insert(String statement, Object... args) throws Exception {
        return sql(statement, args).property(MySQLClient.LAST_INSERTED_ID);
    }

    private RowSet<Row> sql(String statement, Object... args) throws Exception {
        return await(env.setup.preparedQuery(statement).execute(Tuple.from(args)));
    }

    private static void eventually(CheckedCondition condition) throws Exception {
        Instant deadline = Instant.now().plusSeconds(5);
        do {
            if (condition.check()) return;
            Thread.sleep(15);
        } while (Instant.now().isBefore(deadline));
        fail("Condition did not become true within 5 seconds");
    }

    @FunctionalInterface
    private interface CheckedCondition { boolean check() throws Exception; }
}
