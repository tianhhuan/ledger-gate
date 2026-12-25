package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.gateway.GwCryptoService;
import io.adminplatform.extension.gateway.GwEpochService;
import io.adminplatform.extension.gateway.GwLedgerBridge;
import io.adminplatform.extension.gateway.UsageRecordEvent;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.ledger.core.LedgerFacade;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class GatewayDataPlaneHttpTest {
    private static final String MASTER = TestEnvironment.randomGatewayMasterKey();
    private static final String KEY = "sk-hub-data-plane-test";
    private static final String UPSTREAM_KEY = "mock-provider-secret";
    private static final String OA = "/v1/chat/completions";
    private static final String AN = "/v1/messages";
    private static final String GM = "/v1beta/models/gm";
    private static final long DEPT_LIMIT = 9_007_199_254_740_993L;
    private static final String OA_FIRST = "data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\n";
    private static final String OA_TAIL = "data: {\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":20,"
            + "\"completion_tokens_details\":{\"reasoning_tokens\":3},\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\ndata: [DONE]\n\n";
    private static final String GEMINI_FIRST = "{\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":1}}";
    private static final String GEMINI_FINAL = "{\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":9,"
            + "\"thoughtsTokenCount\":3,\"cachedContentTokenCount\":2}}";

    @TempDir static Path artifacts;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final Map<String, CompletableFuture<JsonObject>> events = new ConcurrentHashMap<>();
    private final Map<String, JsonObject> seen = new ConcurrentHashMap<>();
    private final AtomicInteger primaryHits = new AtomicInteger();
    private final AtomicInteger backupHits = new AtomicInteger();
    private final AtomicInteger interruptedBackupHits = new AtomicInteger();
    private final AtomicInteger duplicates = new AtomicInteger();
    private final Promise<Void> finishOpenAi = Promise.promise();
    private final Promise<Void> interruptUpstream = Promise.promise();
    private final CountDownLatch cancelObserved = new CountDownLatch(1);

    private TestEnvironment env;
    private HttpServer mock;
    private EventBus bus;
    private Pool appPool;
    private long keyId;
    private long openAiProvider;
    private long poolProvider;
    private long poolKeyA;
    private long poolKeyB;
    private final AtomicInteger keyAStatus = new AtomicInteger(429);
    private final AtomicInteger keyBStatus = new AtomicInteger();
    private final AtomicInteger keyAHits = new AtomicInteger();
    private final AtomicInteger keyBHits = new AtomicInteger();

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        mock = await(env.vertx.createHttpServer().requestHandler(this::mockRequest).listen(0, "127.0.0.1"));
        openAiProvider = provider("openai", "OPENAI", 3000);
        long anthropic = provider("anthropic", "ANTHROPIC", 3000);
        long gemini = provider("gemini", "GEMINI", 3000);
        long failing = provider("primary", "OPENAI", 1000);
        long backup = provider("backup", "OPENAI", 3000);
        long silent = provider("silent", "OPENAI", 300);
        long brokenBackup = provider("interrupted-backup", "OPENAI", 3000);
        var override = new JsonObject().put("outputPriceNanoUsdPerMillionTokens", "3000000");
        target(route("oa", "CHAT"), openAiProvider, "openai-model", 1, override);
        target(route("embed", "EMBEDDING"), openAiProvider, "embedding-upstream", 1, null);
        target(route("image", "IMAGE"), openAiProvider, "image-upstream", 1, null);
        target(route("an", "CHAT"), anthropic, "anthropic-model", 1, null);
        target(route("gm", "CHAT"), gemini, "gemini-upstream", 1, null);
        target(route("gm-embed", "EMBEDDING"), gemini, "gemini-embed-upstream", 1, null);
        target(route("cross", "CHAT"), anthropic, "placeholder", 1, null);
        target(route("cross-gm", "CHAT"), openAiProvider, "placeholder", 1, null);
        long retry = route("retry", "CHAT");
        target(retry, failing, "primary-model", 1, null);
        target(retry, backup, "backup-model", 2, null);
        long timeout = route("silent", "CHAT");
        target(timeout, silent, "silent-model", 1, null);
        target(timeout, backup, "backup-model", 2, null);
        long interrupted = route("interrupted", "CHAT");
        target(interrupted, openAiProvider, "interrupted", 1, null);
        target(interrupted, brokenBackup, "never", 2, null);
        long onlyFailing = route("only-failing", "CHAT");
        target(onlyFailing, failing, "primary-model", 1, null);
        target(route("cancel", "CHAT"), openAiProvider, "cancel", 1, null);
        route("empty", "CHAT");
        long disabled = route("disabled", "CHAT");
        execute("UPDATE gw_model_route SET enabled=0 WHERE id=?", disabled);
        poolProvider = provider("pool", "OPENAI", 3000);
        long poolBackup = provider("pool-backup", "OPENAI", 3000);
        poolKeyA = providerKey(poolProvider, "key-a", 0);
        poolKeyB = providerKey(poolProvider, "key-b", 10);
        long poolRoute = route("pooled", "CHAT");
        execute("""
                UPDATE gw_model_route SET routing_strategy='CACHE_AFFINITY',sticky_ttl_sec=60,pricing_config_json=?
                WHERE id=?
                """, new JsonObject().put("tieredPricing", tier(9, "5000000")), poolRoute);
        target(poolRoute, poolProvider, "pool-model", 1, new JsonObject().put("tieredPricing", tier(10, "20000000")));
        target(poolRoute, poolBackup, "pool-model", 2, null);
        keyId = key(KEY, null, null, null, null, new JsonArray(), "ACTIVE", null);
        key("sk-hub-rpm", 1, null, null, null, new JsonArray(), "ACTIVE", null);
        key("sk-hub-tpm", null, 5, null, null, new JsonArray(), "ACTIVE", null);
        key("sk-hub-monthly", null, null, DEPT_LIMIT, null, new JsonArray(), "ACTIVE", null);
        key("sk-hub-total", null, null, null, DEPT_LIMIT, new JsonArray(), "ACTIVE", null);
        key("sk-hub-zero-rpm", 0, null, null, null, new JsonArray(), "ACTIVE", null);
        key("sk-hub-zero-tpm", null, 0, null, null, new JsonArray(), "ACTIVE", null);
        key("sk-hub-zero-monthly", null, null, 0L, null, new JsonArray(), "ACTIVE", null);
        key("sk-hub-zero-total", null, null, null, 0L, new JsonArray(), "ACTIVE", null);
        key("sk-hub-restricted", null, null, null, null, new JsonArray(List.of("an", "gm", "disabled")), "ACTIVE", null);
        long zeroDept = insert("INSERT INTO sys_dept(name) VALUES (?)", "Zero gateway budget");
        long zeroDeptKey = key("sk-hub-zero-dept", null, null, null, null, new JsonArray(), "ACTIVE", null);
        execute("UPDATE gw_virtual_key SET dept_id=? WHERE id=?", zeroDept, zeroDeptKey);
        key("sk-hub-disabled", null, null, null, null, new JsonArray(), "DISABLED", null);
        key("sk-hub-expired", null, null, null, null, new JsonArray(), "ACTIVE",
                java.time.LocalDateTime.now(ZoneOffset.UTC).minusSeconds(10));

        var fixture = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appPool = context.getService(Pool.class).orElseThrow();
                bus = context.getService(Vertx.class).orElseThrow().eventBus();
                bus.<JsonObject>consumer(UsageRecordEvent.ADDRESS, message -> {
                    var future = events.get(message.body().getString("requestId"));
                    if (future != null && !future.complete(message.body())) duplicates.incrementAndGet();
                });
            }
        };
        var flags = Map.of("APP_LEDGER_EXTENSION_ENABLED", "true", "APP_AI_GATEWAY_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER, "APP_AI_GATEWAY_EXTENSION_CIRCUIT_FAILURE_THRESHOLD", "2",
                "APP_AI_GATEWAY_EXTENSION_CIRCUIT_COOLDOWN_MS", "10000", "APP_AI_GATEWAY_EXTENSION_SNAPSHOT_REFRESH_MS", "200",
                "HTTP_TIMEOUT_MS", "150", "MYSQL_POOL_SIZE", "1");
        var ledger = new java.util.concurrent.atomic.AtomicReference<LedgerFacade>();
        var ledgerFixture = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                ledger.set(context.getService(LedgerFacade.class).orElseThrow());
            }
        };
        env.application = await(Main.start(env.config(env.port, false, flags),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), ledgerFixture, fixture)));
        await(new GwLedgerBridge(ledger.get()).grantDept(1, YearMonth.now(ZoneOffset.UTC), DEPT_LIMIT, "g2-integration-budget"));
        refreshByEpoch();
        eventually(() -> status(get("/v1/models", KEY)) == 200
                && status(post(OA, KEY, chat("oa", false)).response()) == 200);
    }

    @AfterAll void stop() throws Exception {
        try {
            if (mock != null) await(mock.close());
        } finally {
            if (env != null) env.close();
        }
        assertEquals(0, duplicates.get(), "One usage event per inference");
    }

    @Test @Order(1) void openAiStreamsFirstChunkBeforeCompletionAndBillsBothPrices() throws Exception {
        var request = request(OA, KEY, chat("oa", true).put("stream_options", new JsonObject().put("other", true)));
        var response = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).get(4, TimeUnit.SECONDS);
        try (InputStream stream = response.body()) {
            assertEquals(200, response.statusCode());
            assertEquals(OA_FIRST, new String(stream.readNBytes(OA_FIRST.length()), StandardCharsets.UTF_8));
            assertFalse(finishOpenAi.future().isComplete());
            assertFalse(events.get(id(request)).isDone());
            var received = seen.get(id(request));
            assertEquals("openai-model", received.getJsonObject("body").getString("model"));
            assertEquals(new JsonObject().put("other", true).put("include_usage", true),
                    received.getJsonObject("body").getJsonObject("stream_options"));
            assertEquals("Bearer " + UPSTREAM_KEY, received.getString("authorization"));
            assertNull(received.getString("apiKey"));
            assertNull(received.getString("googleKey"));
            assertNull(received.getString("hop"));
            assertEquals("present", received.getString("default"));
            finishOpenAi.complete();
            assertEquals(OA_TAIL, new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            finishOpenAi.tryComplete();
        }
        var usage = usage(request);
        assertTokens(usage, 6, 17, 3, 4, 0);
        assertEquals("58", usage.getString("billedNanoUsd"));
        assertEquals("78", usage.getString("upstreamCostNanoUsd"));
        assertEquals(keyId, usage.getLong("virtualKeyId"));
        assertEquals(openAiProvider, usage.getLong("providerId"));
        assertEquals("OPENAI", usage.getString("inboundProtocol"));
        assertEquals("OPENAI", usage.getString("upstreamProtocol"));
        assertEquals("oa", usage.getString("modelCode"));
        assertEquals("openai-model", usage.getString("upstreamModel"));
        assertEquals("CHAT", usage.getString("routeType"));
        assertEquals(200, usage.getInteger("statusCode"));
        assertEquals("127.0.0.1", usage.getString("clientIp"));
        assertNotNull(Instant.parse(usage.getString("createdAt")));
        assertTrue(usage.getBoolean("isStream"));
        assertFalse(usage.getBoolean("transcoded"));
        assertFalse(usage.getBoolean("usageEstimated"));
        assertTrue(usage.getLong("ttftMs") >= 0);
        assertTrue(usage.getLong("latencyMs") >= usage.getLong("ttftMs"));

        var explicit = post(OA, KEY, chat("oa", true).put("stream_options", new JsonObject().put("include_usage", false)));
        assertEquals(200, status(explicit.response()));
        assertFalse(seen.get(id(explicit.request())).getJsonObject("body").getJsonObject("stream_options").getBoolean("include_usage"));
    }

    @Test @Order(2) void openAiNonstreamEmbeddingsImagesAndUsageFallback() throws Exception {
        var nonstream = post(OA, KEY, chat("oa", false));
        assertEquals(200, status(nonstream.response()));
        assertTokens(usage(nonstream.request()), 7, 2, 0, 0, 0);
        var embedding = post("/v1/embeddings", KEY, new JsonObject().put("model", "embed").put("input", "text"));
        assertEquals(200, status(embedding.response()));
        assertTokens(usage(embedding.request()), 12, 0, 0, 0, 0);
        assertEquals("embedding-upstream", seen.get(id(embedding.request())).getJsonObject("body").getString("model"));

        var image = post("/v1/images/generations", KEY, new JsonObject().put("model", "image")
                .put("prompt", "draw").put("size", "1024x1024").put("quality", "hd").put("n", 3));
        assertEquals(200, status(image.response()));
        assertEquals(2, new JsonObject(image.response().body()).getJsonArray("data").size());
        var imageUsage = usage(image.request());
        assertEquals("250", imageUsage.getString("billedNanoUsd"));
        assertEquals("250", imageUsage.getString("upstreamCostNanoUsd"));
        assertFalse(imageUsage.getBoolean("usageEstimated"));

        var estimated = post(OA, KEY, chat("oa", false).put("omit_usage", true));
        assertEquals(200, status(estimated.response()));
        var estimate = usage(estimated.request());
        assertTrue(estimate.getBoolean("usageEstimated"));
        assertTrue(estimate.getLong("inputTokens") > 0);
        assertTrue(estimate.getLong("outputTokens") > 0);
    }

    @Test @Order(3) void anthropicStreamsAndParsesCacheDimensionsWithNativeHeaders() throws Exception {
        var streaming = post(AN, KEY, chat("an", true), "x-api-key", KEY,
                "anthropic-version", "2024-01-01", "anthropic-beta", "test-beta");
        assertEquals(200, status(streaming.response()));
        assertTrue(streaming.response().body().contains("message_delta"));
        var upstream = seen.get(id(streaming.request()));
        assertEquals(UPSTREAM_KEY, upstream.getString("apiKey"));
        assertEquals("2024-01-01", upstream.getString("version"));
        assertEquals("test-beta", upstream.getString("beta"));
        assertNull(upstream.getString("authorization"));
        var interrupted = usage(streaming.request());
        assertTokens(interrupted, 11, 8, 0, 4, 3);
        assertEquals(200, interrupted.getInteger("statusCode"));
        assertEquals("STREAM_INCOMPLETE", interrupted.getString("errorCode"));

        var normal = post(AN, KEY, chat("an", false));
        assertEquals(200, status(normal.response()));
        assertEquals("2023-06-01", seen.get(id(normal.request())).getString("version"));
        assertTokens(usage(normal.request()), 1, 2, 0, 3, 4);
    }

    @Test @Order(4) void geminiStripsQueryCredentialsAndHandlesSseAndJsonArrayStreaming() throws Exception {
        var stream = post(GM + ":streamGenerateContent?key=" + KEY + "&alt=sse&%6bey=other-secret&x=one&x=two",
                null, new JsonObject().put("contents", new JsonArray()));
        assertEquals(200, status(stream.response()));
        assertEquals("data: " + GEMINI_FIRST + "\n\ndata: " + GEMINI_FINAL + "\n\n", stream.response().body());
        var received = seen.get(id(stream.request()));
        assertEquals("/gemini/v1beta/models/gemini-upstream:streamGenerateContent?alt=sse&x=one&x=two", received.getString("uri"));
        assertEquals(UPSTREAM_KEY, received.getString("googleKey"));
        assertNull(received.getString("authorization"));
        assertTokens(usage(stream.request()), 3, 9, 3, 2, 0);
        for (String endpoint : List.of(GM + ":streamGenerateContent", GM + ":generateContent",
                "/v1beta/models/gm-embed:embedContent")) {
            var json = post(endpoint, null, new JsonObject(), "x-goog-api-key", KEY);
            assertEquals(200, status(json.response()));
            assertTokens(usage(json.request()), 3, 9, 3, 2, 0);
        }
    }

    @Test @Order(5) void listsAllAuthorizedRoutesAndChecksKeyPriorityExpiryAndType() throws Exception {
        for (String path : List.of("/v1/models", "/v1beta/models")) {
            var response = get(path + "?key=sk-hub-restricted", null);
            assertEquals(200, status(response));
            var catalog = new JsonObject(response.body()).getJsonArray(path.startsWith("/v1beta") ? "models" : "data");
            assertEquals(2, catalog.size());
            var identifiers = catalog.stream().map(JsonObject.class::cast)
                    .map(item -> item.getString(path.startsWith("/v1beta") ? "name" : "id")).toList();
            assertEquals(path.startsWith("/v1beta") ? List.of("models/an", "models/gm") : List.of("an", "gm"), identifiers);
            for (String invalid : List.of("unknown", "sk-hub-disabled", "sk-hub-expired")) {
                assertEquals(401, status(get(path, invalid)));
            }
        }
        assertError(401, "INVALID_API_KEY", post(OA + "?key=" + KEY, "bad", chat("oa", false),
                "x-api-key", KEY));
        assertError(403, "MODEL_NOT_ALLOWED", post(OA, "sk-hub-restricted", chat("oa", false)));
        assertError(403, "MODEL_NOT_ALLOWED", post("/v1/embeddings", KEY, chat("oa", false)));
        assertError(403, "MODEL_NOT_ALLOWED", post(OA, KEY, chat("disabled", false)));
        assertError(503, "NO_UPSTREAM", post(OA, KEY, chat("empty", false)));
    }

    @Test @Order(6) void failsOverBeforeFirstDataAndSkipsCircuitOpenTarget() throws Exception {
        for (int index = 0; index < 3; index++) {
            var result = post(OA, KEY, chat("retry", true));
            assertEquals(200, status(result.response()));
            assertEquals(OA_FIRST + OA_TAIL, result.response().body());
            var usage = usage(result.request());
            assertEquals("backup-model", usage.getString("upstreamModel"));
            var attempts = usage.getJsonObject("diagnostics").getJsonArray("attempts");
            assertEquals(index < 2 ? 2 : 1, attempts.size());
            if (index < 2) {
                assertEquals(503, attempts.getJsonObject(0).getInteger("upstreamStatus"));
                assertEquals("CHANNEL_FAILURE", attempts.getJsonObject(0).getString("action"));
            }
            assertEquals("SUCCESS", attempts.getJsonObject(attempts.size() - 1).getString("action"));
            assertFalse(attempts.encode().contains(UPSTREAM_KEY));
        }
        assertEquals(2, primaryHits.get());
        assertEquals(3, backupHits.get());

        var timeout = post(OA, KEY, chat("silent", true));
        assertEquals(200, status(timeout.response()));
        var recovered = usage(timeout.request());
        assertEquals("backup-model", recovered.getString("upstreamModel"));
        var first = recovered.getJsonObject("diagnostics").getJsonArray("attempts").getJsonObject(0);
        // The silent fixture sends real 200 headers, then stalls before the first body byte.
        assertEquals(200, first.getInteger("upstreamStatus"));
        assertNotEquals("UPSTREAM_HTTP_ERROR", first.getString("errorCode"));
        assertTrue(first.containsKey("exceptionType"));
        assertTrue(first.getLong("durationMs") > 0);
        assertError(502, "UPSTREAM_UNAVAILABLE", post(OA, KEY, chat("only-failing", false)));
    }

    @Test @Order(7) void neverRetriesAfterCommitAndPublishesOneEventForClientDisconnect() throws Exception {
        var request = request(OA, KEY, chat("interrupted", true));
        var response = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).get(4, TimeUnit.SECONDS);
        try (var stream = response.body()) {
            assertEquals(OA_FIRST, new String(stream.readNBytes(OA_FIRST.length()), StandardCharsets.UTF_8));
            interruptUpstream.complete();
            assertThrows(java.io.IOException.class, stream::readAllBytes);
        } finally {
            interruptUpstream.tryComplete();
        }
        assertEquals("UPSTREAM_STREAM_INTERRUPTED", usage(request).getString("errorCode"));
        assertEquals(0, interruptedBackupHits.get());

        var cancel = request(OA, KEY, chat("cancel", true));
        var pending = http.sendAsync(cancel, HttpResponse.BodyHandlers.ofInputStream()).get(4, TimeUnit.SECONDS);
        try (var stream = pending.body()) {
            assertEquals(OA_FIRST, new String(stream.readNBytes(OA_FIRST.length()), StandardCharsets.UTF_8));
        }
        assertTrue(cancelObserved.await(4, TimeUnit.SECONDS), "Gateway cancels the upstream on disconnect");
        var event = usage(cancel);
        assertEquals(499, event.getInteger("statusCode"));
        assertEquals("CLIENT_DISCONNECTED", event.getString("errorCode"));
        assertEquals("cancel", event.getString("upstreamModel"));
    }

    @Test @Order(8) void luaChecksAllWatermarksAndExactZerosWithoutChargingBlockedRpm() throws Exception {
        // Guard against crossing to another UTC minute between seeding a minute bucket and issuing a request.
        if (Math.floorMod(Instant.now().getEpochSecond(), 60) >= 56) {
            Thread.sleep((61 - Math.floorMod(Instant.now().getEpochSecond(), 60)) * 1000);
        }
        assertEquals(200, status(post(OA, "sk-hub-rpm", chat("oa", false)).response()));
        assertError(429, "RPM_EXCEEDED", post(OA, "sk-hub-rpm", chat("oa", false)));
        assertEquals("1", redisGet(rpm("sk-hub-rpm")));
        var seconds = await(env.redis.send(Request.cmd(Command.TTL).arg(env.prefix + rpm("sk-hub-rpm"))));
        assertTrue(seconds.toLong() > 0 && seconds.toLong() <= 120);

        set("gw:rl:tpm:" + lookup("sk-hub-tpm") + ":" + minute(), "5");
        assertError(429, "TPM_EXCEEDED", post(AN, "sk-hub-tpm", chat("an", false)));
        assertNull(redisGet(rpm("sk-hub-tpm")));

        String monthly = "gw:spend:key:" + lookup("sk-hub-monthly") + ":" + month();
        set(monthly, Long.toString(DEPT_LIMIT - 1));
        assertEquals(200, status(post(OA, "sk-hub-monthly", chat("oa", false)).response()));
        set(monthly, Long.toString(DEPT_LIMIT));
        assertError(429, "KEY_MONTHLY_QUOTA_EXCEEDED", post(OA, "sk-hub-monthly", chat("oa", false)));
        assertEquals("1", redisGet(rpm("sk-hub-monthly")));

        set("gw:spend:key:" + lookup("sk-hub-total") + ":total", Long.toString(DEPT_LIMIT));
        assertError(429, "KEY_TOTAL_QUOTA_EXCEEDED", post(GM + ":generateContent", "sk-hub-total", new JsonObject()));
        assertNull(redisGet(rpm("sk-hub-total")));
        assertError(429, "DEPT_BUDGET_EXCEEDED", post(AN, "sk-hub-zero-dept", chat("an", false)));
        assertNull(redisGet(rpm("sk-hub-zero-dept")));

        for (var limit : Map.of("rpm", "RPM_EXCEEDED", "tpm", "TPM_EXCEEDED", "monthly",
                "KEY_MONTHLY_QUOTA_EXCEEDED", "total", "KEY_TOTAL_QUOTA_EXCEEDED").entrySet()) {
            String key = "sk-hub-zero-" + limit.getKey();
            assertError(429, limit.getValue(), post(OA, key, chat("oa", false)));
            assertNull(redisGet(rpm(key)));
        }

        String spent = "gw:spend:dept:1:" + month();
        String frozen = "gw:frozen:dept:1:" + month();
        try {
            set(spent, Long.toString(DEPT_LIMIT - 2));
            set(frozen, "1");
            assertEquals(200, status(post(OA, KEY, chat("oa", false)).response()));
            String rpmBefore = redisGet(rpm(KEY));
            set(frozen, "2");
            assertError(429, "DEPT_BUDGET_EXCEEDED", post(AN, KEY, chat("an", false)));
            assertError(429, "DEPT_BUDGET_EXCEEDED", post(GM + ":generateContent", KEY, new JsonObject()));
            assertEquals(rpmBefore, redisGet(rpm(KEY)));
        } finally {
            delete(spent);
            delete(frozen);
        }
    }

    @Test @Order(9) void servesCrossProtocolAndReturnsNativeErrorsOnInvalidInput() throws Exception {
        var oaReq = new JsonObject().put("model", "cross").put("stream", false)
                .put("messages", new JsonArray().add(new JsonObject().put("role", "user").put("content", "hi")));
        assertEquals(200, status(post(OA, KEY, oaReq).response()));
        var anReq = new JsonObject().put("model", "oa").put("stream", false).put("max_tokens", 16)
                .put("messages", new JsonArray().add(new JsonObject().put("role", "user").put("content", "hi")));
        assertEquals(200, status(post(AN, KEY, anReq).response()));
        var gmReq = new JsonObject().put("contents", new JsonArray()
                .add(new JsonObject().put("role", "user").put("parts", new JsonArray().add(new JsonObject().put("text", "hi")))));
        assertEquals(200, status(post("/v1beta/models/cross-gm:generateContent", KEY, gmReq).response()));
        assertError(400, "INVALID_REQUEST", post("/v1beta/models/cross-gm:generateContent", KEY, new JsonObject()));
    }

    @Test @Order(10) void rotatesKeysBeforeTargetFailoverAndPersistsUsageAndCooldown() throws Exception {
        var request = chat("pooled", false);
        var first = post(OA, KEY, request, "X-GW-Affinity-Key", "same");
        var firstUsage = assertPooled(first, poolKeyB, "CHAT_COMPLETIONS");
        assertEquals("41", firstUsage.getString("billedNanoUsd"));
        assertEquals("20", firstUsage.getString("upstreamCostNanoUsd"));
        assertEquals(1, keyAHits.get());
        eventually(() -> await(env.setup.preparedQuery("""
                SELECT provider_key_id,api_surface FROM gw_usage_log WHERE request_id=?
                """).execute(Tuple.of(id(first.request())))).stream().anyMatch(row ->
                Long.valueOf(poolKeyB).equals(row.getLong("provider_key_id"))
                        && "CHAT_COMPLETIONS".equals(row.getString("api_surface"))));

        keyAStatus.set(0);
        assertPooled(post(OA, KEY, request, "X-GW-Affinity-Key", "same"), poolKeyB, "CHAT_COMPLETIONS");
        assertEquals(1, keyAHits.get());
        assertPooled(post(OA, KEY, request, "X-GW-Affinity-Key", "another"), poolKeyB, "CHAT_COMPLETIONS");
        assertEquals(1, keyAHits.get(), "Retry-After keeps A out even for a new affinity");
        resetKey(poolKeyA);
        assertPooled(post(OA, KEY, request, "X-GW-Affinity-Key", "same"), poolKeyB, "CHAT_COMPLETIONS");
        var canonical = post(AN, KEY, request.copy().put("max_tokens", 20)
                .put("messages", new JsonArray().add(new JsonObject().put("role", "user").put("content", "hello"))),
                "X-Session-Id", "another");
        var canonicalUsage = assertPooled(canonical, poolKeyB, "MESSAGES");
        assertEquals(firstUsage.getString("billedNanoUsd"), canonicalUsage.getString("billedNanoUsd"));
        assertEquals(firstUsage.getString("upstreamCostNanoUsd"), canonicalUsage.getString("upstreamCostNanoUsd"));

        keyBStatus.set(401);
        assertPooled(post(OA, KEY, request, "X-GW-Affinity-Key", "same"), poolKeyA, "CHAT_COMPLETIONS");
        keyAStatus.set(401);
        var fallback = post(OA, KEY, request, "X-GW-Affinity-Key", "same");
        var fallbackUsage = assertPooled(fallback, null, "CHAT_COMPLETIONS");
        assertNotEquals(poolProvider, fallbackUsage.getLong("providerId"));
        int a = keyAHits.get();
        int b = keyBHits.get();
        assertPooled(post(OA, KEY, request, "X-GW-Affinity-Key", "new"), null, "CHAT_COMPLETIONS");
        assertEquals(a, keyAHits.get());
        assertEquals(b, keyBHits.get());

        keyAStatus.set(0);
        resetKey(poolKeyA);
        assertPooled(post(OA, KEY, request, "X-GW-Affinity-Key", "reset"), poolKeyA, "CHAT_COMPLETIONS");
        assertEquals(a + 1, keyAHits.get(), "401/429 must not open the target circuit");
    }

    private JsonObject assertPooled(Result result, Long providerKeyId, String surface) throws Exception {
        assertEquals(200, status(result.response()), result.response()::body);
        var event = usage(result.request());
        assertEquals(providerKeyId, event.getLong("providerKeyId"));
        assertEquals(surface, event.getString("apiSurface"));
        return event;
    }

    private void resetKey(long keyId) throws Exception {
        await(bus.request("gw.key.cooldown.reset", keyId));
    }

    @Test @Order(11) void ignoresSpoofedForwardingHeadersWithoutTrustedProxies() throws Exception {
        long restricted = key("sk-hub-xff-spoof", null, null, null, null, new JsonArray(), "ACTIVE", null);
        execute("UPDATE gw_virtual_key SET allowed_cidrs_json=? WHERE id=?", new JsonArray().add("198.51.100.0/24"), restricted);
        bus.publish(GwEpochService.CHANGED, new JsonObject());
        eventually(() -> status(get("/v1/models", "sk-hub-xff-spoof")) == 403);
        var result = post(OA, "sk-hub-xff-spoof", chat("oa", false), "X-Forwarded-For", "198.51.100.7",
                "X-Real-IP", "198.51.100.7");
        assertEquals(403, status(result.response()));
        assertEquals("IP_NOT_ALLOWED", new JsonObject(result.response().body()).getJsonObject("error").getString("code"));
    }

    @Test @Order(12) void refreshesByEventAndEpochAndServesInferenceAfterSqlPoolCloses() throws Exception {
        assertEquals(401, status(get("/v1/models", "sk-hub-event")));
        key("sk-hub-event", null, null, null, null, new JsonArray(), "ACTIVE", null);
        bus.publish(GwEpochService.CHANGED, new JsonObject());
        eventually(() -> status(get("/v1/models", "sk-hub-event")) == 200);

        assertEquals(401, status(get("/v1/models", "sk-hub-epoch")));
        key("sk-hub-epoch", null, null, null, null, new JsonArray(), "ACTIVE", null);
        refreshByEpoch();
        eventually(() -> status(get("/v1/models", "sk-hub-epoch")) == 200);

        keyAStatus.set(429);
        keyBStatus.set(0);
        resetKey(poolKeyB);
        await(appPool.close());
        assertEquals(200, status(get("/v1/models", "sk-hub-epoch")));
        var result = post(OA, "sk-hub-epoch", chat("oa", false));
        assertEquals(200, status(result.response()));
        assertTokens(usage(result.request()), 7, 2, 0, 0, 0);
        assertEquals(0L, await(env.setup.preparedQuery("SELECT COUNT(*) FROM gw_usage_log WHERE request_id=?")
                .execute(Tuple.of(id(result.request())))).iterator().next().getLong(0));
        var pooled = post(OA, "sk-hub-epoch", chat("pooled", false), "X-GW-Affinity-Key", "closed-pool");
        var usage = assertPooled(pooled, poolKeyB, "CHAT_COMPLETIONS");
        assertEquals("41", usage.getString("billedNanoUsd"));
        assertEquals("20", usage.getString("upstreamCostNanoUsd"));
        int a = keyAHits.get();
        assertPooled(post(OA, "sk-hub-epoch", chat("pooled", false), "X-GW-Affinity-Key", "closed-pool"),
                poolKeyB, "CHAT_COMPLETIONS");
        assertEquals(a, keyAHits.get());
    }

    private void mockRequest(HttpServerRequest request) {
        request.body().onSuccess(buffer -> {
            var payload = buffer.toJsonObject();
            String trace = request.getHeader("X-Request-Id");
            seen.put(trace, new JsonObject().put("uri", request.uri()).put("body", payload)
                    .put("authorization", request.getHeader("Authorization")).put("apiKey", request.getHeader("x-api-key"))
                    .put("googleKey", request.getHeader("x-goog-api-key")).put("version", request.getHeader("anthropic-version"))
                    .put("beta", request.getHeader("anthropic-beta")).put("default", request.getHeader("x-provider-default"))
                    .put("hop", request.getHeader("x-test-hop")));
            var response = request.response();
            var context = Vertx.currentContext();
            String model = payload.getString("model", "");
            if (model.equals("pool-model")) {
                String auth = request.getHeader("Authorization");
                int failure = 0;
                if ("Bearer key-a".equals(auth)) {
                    keyAHits.incrementAndGet();
                    failure = keyAStatus.get();
                } else if ("Bearer key-b".equals(auth)) {
                    keyBHits.incrementAndGet();
                    failure = keyBStatus.get();
                }
                if (failure != 0) response.setStatusCode(failure).putHeader("Retry-After", "120").end();
                else json(request, """
                        {"id":"chat-test","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                        "usage":{"prompt_tokens":10,"completion_tokens":2,"prompt_tokens_details":{"cached_tokens":3}}}
                        """);
            } else if (request.path().startsWith("/primary/")) {
                primaryHits.incrementAndGet();
                response.setStatusCode(503).end("upstream failure");
            } else if (request.path().startsWith("/backup/")) {
                backupHits.incrementAndGet();
                response.putHeader("content-type", "text/event-stream").end(OA_FIRST + OA_TAIL);
            } else if (request.path().startsWith("/silent/")) {
                response.setChunked(true).putHeader("content-type", "text/event-stream").writeHead();
                env.vertx.setTimer(1200, ignored -> { if (!response.closed()) response.end(OA_FIRST); });
            } else if (request.path().startsWith("/interrupted-backup/")) {
                interruptedBackupHits.incrementAndGet();
                response.end("{}");
            } else if (request.path().startsWith("/gemini/")) {
                if ("sse".equals(request.getParam("alt"))) {
                    fragmented(request, "text/event-stream", "data: " + GEMINI_FIRST + "\n\ndata: " + GEMINI_FINAL + "\n\n");
                } else {
                    String json = request.path().endsWith(":streamGenerateContent")
                            ? "[" + GEMINI_FIRST + "," + GEMINI_FINAL + "]" : GEMINI_FINAL;
                    fragmented(request, "application/json", json);
                }
            } else if (request.path().startsWith("/anthropic/")) {
                if (payload.getBoolean("stream", false)) {
                    fragmented(request, "text/event-stream", "data: {\"type\":\"message_start\",\"message\":{\"usage\":"
                            + "{\"input_tokens\":11,\"cache_read_input_tokens\":4,\"cache_creation_input_tokens\":3}}}\n\n"
                            + "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":8}}\n\n");
                } else json(request, "{\"usage\":{\"input_tokens\":1,\"output_tokens\":2,\"cache_read_input_tokens\":3,"
                        + "\"cache_creation_input_tokens\":4}}");
            } else if (model.equals("interrupted")) {
                response.setChunked(true).putHeader("content-type", "text/event-stream").write(OA_FIRST);
                interruptUpstream.future().onSuccess(ignored -> context.runOnContext(nothing -> response.reset()));
            } else if (model.equals("cancel")) {
                response.closeHandler(ignored -> cancelObserved.countDown()).setChunked(true)
                        .putHeader("content-type", "text/event-stream").write(OA_FIRST);
            } else if (model.equals("embedding-upstream")) {
                json(request, "{\"data\":[{\"embedding\":[1,2,3]}],\"usage\":{\"prompt_tokens\":12}}");
            } else if (model.equals("image-upstream")) {
                fragmented(request, "application/json", "{\"data\":[{\"url\":\"https://mock/1\"},{\"b64_json\":\"mock\"}]}");
            } else if (payload.getBoolean("stream", false)) {
                response.setChunked(true).putHeader("content-type", "text/event-stream").write(OA_FIRST);
                finishOpenAi.future().onSuccess(ignored -> context.runOnContext(nothing -> {
                    response.write(OA_TAIL.substring(0, 22));
                    env.vertx.setTimer(30, timer -> response.end(OA_TAIL.substring(22)));
                }));
            } else if (payload.getBoolean("omit_usage", false)) {
                json(request, "{\"choices\":[{\"message\":{\"content\":\"text\"}}]}");
            } else {
                json(request, "{\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2}}");
            }
        });
    }

    private void fragmented(HttpServerRequest request, String type, String content) {
        request.response().setChunked(true).putHeader("content-type", type).write(content.substring(0, 23));
        env.vertx.setTimer(25, ignored -> request.response().end(content.substring(23)));
    }

    private static void json(HttpServerRequest request, String data) {
        request.response().putHeader("content-type", "application/json").end(data);
    }

    private long provider(String name, String protocol, int timeout) throws Exception {
        var encrypted = new GwCryptoService(MASTER).encrypt(UPSTREAM_KEY);
        return insert("""
                INSERT INTO gw_provider (name,protocol,base_url,api_key_ciphertext,api_key_iv,api_key_masked,
                 default_headers_json,timeout_ms,created_at,updated_at)
                VALUES (?,?,?,?,?,'***',?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, name, protocol, "http://127.0.0.1:" + mock.actualPort() + "/" + name,
                encrypted.ciphertext(), encrypted.iv(), new JsonObject().put("x-provider-default", "present"), timeout);
    }

    private long providerKey(long providerId, String credential, int priority) throws Exception {
        var encrypted = new GwCryptoService(MASTER).encrypt(credential);
        return insert("""
                INSERT INTO gw_provider_key (provider_id,label,api_key_ciphertext,api_key_iv,api_key_masked,
                    priority,created_at,updated_at) VALUES (?,?,?,?,'********',?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, providerId, credential, encrypted.ciphertext(), encrypted.iv(), priority);
    }

    private static JsonObject tier(int threshold, String input) {
        return new JsonObject().put("longContextThresholdTokens", threshold).put("inputPriceNanoUsd", input)
                .put("outputPriceNanoUsd", "3000000").putNull("reasoningPriceNanoUsd")
                .put("cacheReadPriceNanoUsd", "0").put("cacheWritePriceNanoUsd", "0");
    }

    private long route(String name, String type) throws Exception {
        var config = new JsonObject().put("unitPriceNanoUsd", "100").put("specMultipliers",
                new JsonArray().add(new JsonObject().put("specCode", "1024x1024:hd").put("multiplier", "1.25")));
        return insert("""
                INSERT INTO gw_model_route (model_code,display_name,route_type,pricing_mode,
                 input_price_nano_usd,output_price_nano_usd,cache_read_price_nano_usd,cache_write_price_nano_usd,
                 pricing_config_json,created_at,updated_at)
                VALUES (?,?,?,?,1000000,2000000,3000000,4000000,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, name, name, type, "IMAGE".equals(type) ? "PER_IMAGE" : "TOKEN", "IMAGE".equals(type) ? config : null);
    }

    private void target(long route, long provider, String model, int priority, JsonObject price) throws Exception {
        execute("""
                INSERT INTO gw_route_target (route_id,provider_id,upstream_model,priority,upstream_pricing_override_json,
                 created_at,updated_at) VALUES (?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, route, provider, model, priority, price);
    }

    private long key(String secret, Integer rpm, Integer tpm, Long monthly, Long total, JsonArray models, String status,
                     java.time.LocalDateTime expiry) throws Exception {
        return insert("""
                INSERT INTO gw_virtual_key (name,key_type,key_hash,key_prefix,owner_user_id,dept_id,allowed_models_json,
                 rpm_limit,tpm_limit,monthly_quota_nano_usd,total_quota_nano_usd,status,expires_at,created_at,updated_at)
                VALUES (?,'SERVICE',?,'sk-hub-',1,1,?,?,?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, secret.substring(7), hash(secret), models, rpm, tpm, monthly, total, status, expiry);
    }

    private long lookup(String secret) throws Exception {
        return await(env.setup.preparedQuery("SELECT id FROM gw_virtual_key WHERE key_hash=?")
                .execute(Tuple.of(hash(secret)))).iterator().next().getLong(0);
    }

    private static String hash(String secret) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
    }

    private void execute(String query, Object... params) throws Exception {
        await(env.setup.preparedQuery(query).execute(Tuple.from(params)));
    }

    private long insert(String query, Object... params) throws Exception {
        return await(env.setup.preparedQuery(query).execute(Tuple.from(params))).property(MySQLClient.LAST_INSERTED_ID);
    }

    private void refreshByEpoch() throws Exception {
        await(env.redis.send(Request.cmd(Command.INCR).arg(env.prefix + "gw:epoch")));
    }

    private void set(String key, String value) throws Exception {
        await(env.redis.send(Request.cmd(Command.SET).arg(env.prefix + key).arg(value)));
    }

    private void delete(String key) throws Exception {
        await(env.redis.send(Request.cmd(Command.DEL).arg(env.prefix + key)));
    }

    private String redisGet(String key) throws Exception {
        var value = await(env.redis.send(Request.cmd(Command.GET).arg(env.prefix + key)));
        return value == null ? null : value.toString();
    }

    private String rpm(String key) throws Exception { return "gw:rl:rpm:" + lookup(key) + ":" + minute(); }
    private static long minute() { return Instant.now().getEpochSecond() / 60; }
    private static String month() { return YearMonth.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMM")); }

    private HttpResponse<String> get(String path, String credential) throws Exception {
        return http.send(request(path, credential, null), HttpResponse.BodyHandlers.ofString());
    }

    private Result post(String path, String credential, JsonObject body, String... headers) throws Exception {
        var request = request(path, credential, body, headers);
        return new Result(request, http.send(request, HttpResponse.BodyHandlers.ofString()));
    }

    private HttpRequest request(String path, String credential, JsonObject body, String... headers) {
        String id = UUID.randomUUID().toString();
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .header("X-Request-Id", id).timeout(Duration.ofSeconds(8));
        if (credential != null) builder.header("Authorization", "Bearer " + credential);
        if (headers.length > 0) builder.headers(headers);
        if (body != null) {
            events.put(id, new CompletableFuture<>());
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.encode()));
        }
        return builder.build();
    }

    private JsonObject usage(HttpRequest request) throws Exception {
        return events.get(id(request)).get(4, TimeUnit.SECONDS);
    }

    private void assertError(int status, String code, Result result) throws Exception {
        assertEquals(status, status(result.response()), result.response()::body);
        var body = new JsonObject(result.response().body());
        var error = body.getJsonObject("error");
        assertNotNull(error);
        String path = result.request().uri().getPath();
        if (path.startsWith("/v1beta")) {
            assertEquals(status, error.getInteger("code"));
            assertEquals(code, error.getJsonArray("details").getJsonObject(0).getString("reason"));
        } else if (AN.equals(path)) {
            assertEquals("error", body.getString("type"));
            assertEquals(java.util.Set.of("type", "message"), error.fieldNames());
            if (status == 429) assertEquals("rate_limit_error", error.getString("type"));
        } else {
            assertEquals(code, error.getString("code"));
        }
        var event = usage(result.request());
        assertEquals(status, event.getInteger("statusCode"));
        assertEquals(code, event.getString("errorCode"));
        assertEquals("0", event.getString("billedNanoUsd"));
    }

    private static void assertTokens(JsonObject event, long in, long out, long reasoning, long cacheRead, long cacheWrite) {
        assertEquals(List.of(in, out, reasoning, cacheRead, cacheWrite),
                List.of(event.getLong("inputTokens"), event.getLong("outputTokens"), event.getLong("reasoningTokens"),
                        event.getLong("cacheReadTokens"), event.getLong("cacheWriteTokens")));
    }

    private static String id(HttpRequest request) { return request.headers().firstValue("X-Request-Id").orElseThrow(); }
    private static int status(HttpResponse<?> response) { return response.statusCode(); }
    private static JsonObject chat(String model, boolean stream) {
        return new JsonObject().put("model", model).put("stream", stream).put("messages", new JsonArray());
    }

    private static void eventually(CheckedCondition condition) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < until) {
            if (condition.isTrue()) return;
            Thread.sleep(100);
        }
        fail("Gateway configuration did not refresh");
    }

    @FunctionalInterface private interface CheckedCondition { boolean isTrue() throws Exception; }
    private record Result(HttpRequest request, HttpResponse<String> response) {}
}
