package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.gateway.GwCryptoService;
import io.adminplatform.extension.gateway.GwLedgerBridge;
import io.adminplatform.extension.gateway.UsageRecordEvent;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.ledger.core.LedgerFacade;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class GatewayG63HttpTest {
    private static final String MASTER = TestEnvironment.randomGatewayMasterKey();
    private static final String KEY = "sk-hub-g63-test";
    private static final String UPSTREAM_KEY = "mock-g63-secret";

    @TempDir static Path artifacts;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, CompletableFuture<JsonObject>> events = new ConcurrentHashMap<>();
    private final Map<String, JsonObject> seenJson = new ConcurrentHashMap<>();
    private final Map<String, byte[]> seenRaw = new ConcurrentHashMap<>();
    private final AtomicInteger upstreamCalls = new AtomicInteger();
    private final AtomicInteger ttsPrimaryHits = new AtomicInteger();
    private final AtomicInteger ttsSecondaryHits = new AtomicInteger();

    private TestEnvironment env;
    private HttpServer mock;
    private Pool appPool;
    private LedgerFacade ledger;
    private long ttsKey1;
    private long ttsKey2;
    private byte[] wavAudio;

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        mock = await(env.vertx.createHttpServer().requestHandler(this::mockRequest).listen(0, "127.0.0.1"));

        wavAudio = wavPcm(16000, 1, 16, 24000); // 1.5s = 1500ms
        wavAudio[44] = 0x00;
        wavAudio[45] = (byte) 0xFF;
        wavAudio[46] = '-';
        wavAudio[47] = '-';

        long oaResp = provider("oa-resp", "OPENAI", true, 3000, UPSTREAM_KEY);
        long oaLegacy = provider("oa-legacy", "OPENAI", false, 3000, UPSTREAM_KEY);
        long oaFail = provider("oa-fail", "OPENAI", true, 2000, UPSTREAM_KEY);
        long an = provider("an", "ANTHROPIC", false, 3000, UPSTREAM_KEY);
        long gm = provider("gm", "GEMINI", false, 3000, UPSTREAM_KEY);

        long oaTts = provider("oa-tts", "OPENAI", true, 3000, "tts-key-1");
        ttsKey1 = rowId("SELECT id FROM gw_provider_key WHERE provider_id=?", oaTts);
        ttsKey2 = insertProviderKey(oaTts, "backup-key", "tts-key-2", 20, 100);

        var tiered = new JsonObject()
                .put("longContextThresholdTokens", 50)
                .put("inputPriceNanoUsd", "2000000")
                .put("outputPriceNanoUsd", "4000000")
                .put("reasoningPriceNanoUsd", "6000000")
                .put("cacheReadPriceNanoUsd", "500000")
                .put("cacheWritePriceNanoUsd", "1000000");

        target(chatRoute("resp-fast", tiered), oaResp, "gpt-5-resp", 1, null);
        target(chatRoute("resp-legacy", null), oaLegacy, "gpt-4o-chat", 1, null);
        target(chatRoute("resp-an", null), an, "claude-3-7-sonnet", 1, null);
        target(chatRoute("resp-gm", null), gm, "gemini-2.5-pro", 1, null);

        long failoverRoute = chatRoute("resp-failover", null);
        target(failoverRoute, oaFail, "oa-down", 1, null);
        target(failoverRoute, an, "claude-backup", 2, null);

        long sttRoute = audioRoute("stt-sec", "AUDIO_STT", "PER_AUDIO_SECOND", "100000");
        target(sttRoute, oaResp, "whisper-1-upstream", 1, new JsonObject().put("unitPriceNanoUsd", "60000"));
        long sttTokenRoute = chatStyleTokenRoute("stt-token", "AUDIO_STT");
        target(sttTokenRoute, oaResp, "gpt-4o-transcribe", 1, null);

        long ttsRoute = audioRoute("tts-chars", "AUDIO_TTS", "PER_1K_CHARS", "15000000");
        target(ttsRoute, oaTts, "tts-1-upstream", 1, new JsonObject()
                .put("pricingConfigJson", new JsonObject().put("unitPriceNanoUsd", "10000000").put("specMultipliers", new JsonArray())));

        issueVirtualKey();

        var ledgerRef = new java.util.concurrent.atomic.AtomicReference<LedgerFacade>();
        var busRef = new java.util.concurrent.atomic.AtomicReference<EventBus>();
        var fixture = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appPool = context.getService(Pool.class).orElseThrow();
                ledgerRef.set(context.getService(LedgerFacade.class).orElseThrow());
                EventBus bus = context.getService(Vertx.class).orElseThrow().eventBus();
                busRef.set(bus);
                bus.<JsonObject>consumer(UsageRecordEvent.ADDRESS, message -> {
                    var future = events.get(message.body().getString("requestId"));
                    if (future != null) future.complete(message.body());
                });
            }
        };
        var flags = Map.of(
                "APP_LEDGER_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER,
                "APP_AI_GATEWAY_EXTENSION_SNAPSHOT_REFRESH_MS", "200",
                "APP_AI_GATEWAY_EXTENSION_INGESTION_BATCH_SIZE", "1",
                "APP_AI_GATEWAY_EXTENSION_INGESTION_FLUSH_INTERVAL_MS", "50",
                "APP_AI_GATEWAY_EXTENSION_MAX_AUDIO_BODY_BYTES", "131072",
                "MYSQL_POOL_SIZE", "1");
        env.application = await(Main.start(env.config(env.port, false, flags),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), fixture)));
        ledger = ledgerRef.get();
        await(new GwLedgerBridge(ledger).grantDept(1L, YearMonth.now(ZoneOffset.UTC), 90_000_000_000L, "g63-grant"));
        busRef.get().publish(io.adminplatform.extension.gateway.GwEpochService.CHANGED, new JsonObject());
        eventually(() -> getStatus("/v1/models", KEY) == 200);
        // Ensure snapshot contains the granted positive budget
        eventually(() -> postJson("/v1/responses", new JsonObject().put("model", "resp-fast").put("input", "warmup"))
                .response().statusCode() == 200);
    }

    @AfterAll void stop() throws Exception {
        if (mock != null) await(mock.close());
        if (env != null) env.close();
    }

    @Test @Order(1) void responsesFastPathUnaryAndStreamVerify5DAndTieredBilling() throws Exception {
        var unaryReq = new JsonObject()
                .put("model", "resp-fast")
                .put("previous_response_id", "resp_prev_001")
                .put("store", true)
                .put("reasoning", new JsonObject().put("effort", "medium"))
                .put("input", "hello");
        var unary = postJson("/v1/responses", unaryReq);
        assertEquals(200, unary.response().statusCode(), unary.response()::body);
        JsonObject upstreamBody = seenJson.get(reqId(unary.request()));
        assertEquals("gpt-5-resp", upstreamBody.getString("model"));
        assertEquals("resp_prev_001", upstreamBody.getString("previous_response_id"));
        assertEquals(Boolean.TRUE, upstreamBody.getBoolean("store"));
        assertFalse(upstreamBody.containsKey("stream_options"));

        JsonObject unaryEvent = awaitUsage(unary.request());
        assertEquals("RESPONSES", unaryEvent.getString("apiSurface"));
        assertEquals(false, unaryEvent.getBoolean("transcoded"));
        // 80 input total (60 non-cached + 20 cached), > 50 threshold -> tier2 rates apply
        // 60*2 + 20*0.5 + 30*4 + 10*6 = 120 + 10 + 120 + 60 = 310
        assertEquals(60L, unaryEvent.getLong("inputTokens"));
        assertEquals(30L, unaryEvent.getLong("outputTokens"));
        assertEquals(10L, unaryEvent.getLong("reasoningTokens"));
        assertEquals(20L, unaryEvent.getLong("cacheReadTokens"));
        assertEquals("310", unaryEvent.getString("billedNanoUsd"));

        var streamReq = new JsonObject()
                .put("model", "resp-fast")
                .put("stream", true)
                .put("input", "stream test");
        var streamed = postJson("/v1/responses", streamReq);
        assertEquals(200, streamed.response().statusCode());
        assertTrue(streamed.response().body().contains("event: response.completed"));
        JsonObject streamEvent = awaitUsage(streamed.request());
        assertEquals("RESPONSES", streamEvent.getString("apiSurface"));
        assertEquals(25L, streamEvent.getLong("inputTokens"));
        assertEquals(15L, streamEvent.getLong("outputTokens"));
        assertEquals(5L, streamEvent.getLong("reasoningTokens"));
        assertEquals(10L, streamEvent.getLong("cacheReadTokens"));
    }

    @Test @Order(2) void responsesCrossProtocolAndPreviousResponseIdGuardAndFailover() throws Exception {
        int callsBefore = upstreamCalls.get();
        var guardRes = postJson("/v1/responses", new JsonObject()
                .put("model", "resp-an")
                .put("previous_response_id", "resp_prev_blocked")
                .put("input", "hi"));
        assertEquals(400, guardRes.response().statusCode());
        JsonObject errBody = new JsonObject(guardRes.response().body()).getJsonObject("error");
        assertEquals("invalid_request_error", errBody.getString("type"));
        assertEquals("unsupported_parameter", errBody.getString("code"));
        assertEquals(callsBefore, upstreamCalls.get());
        awaitUsage(guardRes.request());

        // Legacy OpenAI (supportsResponsesApi = false) -> /v1/chat/completions -> Responses
        var legacyUnary = postJson("/v1/responses", new JsonObject()
                .put("model", "resp-legacy")
                .put("instructions", "Be short")
                .put("input", "ping"));
        assertEquals(200, legacyUnary.response().statusCode(), legacyUnary.response()::body);
        JsonObject legacyResp = new JsonObject(legacyUnary.response().body());
        assertEquals("response", legacyResp.getString("object"));
        assertEquals("completed", legacyResp.getString("status"));
        assertEquals("/v1/chat/completions", seenJson.get(reqId(legacyUnary.request())).getString("_path"));
        assertEquals(true, awaitUsage(legacyUnary.request()).getBoolean("transcoded"));

        // Anthropic streaming with thinking + tool calling -> Responses SSE
        var anStream = postJson("/v1/responses", new JsonObject()
                .put("model", "resp-an")
                .put("stream", true)
                .put("tools", new JsonArray().add(new JsonObject()
                        .put("type", "function").put("name", "lookup").put("description", "Lookup")
                        .put("parameters", new JsonObject().put("type", "object"))))
                .put("input", "call tool"));
        assertEquals(200, anStream.response().statusCode());
        String anSse = anStream.response().body();
        assertTrue(anSse.contains("event: response.created"));
        assertTrue(anSse.contains("event: response.reasoning_summary_text.delta"));
        assertTrue(anSse.contains("event: response.output_text.delta"));
        assertTrue(anSse.contains("event: response.function_call_arguments.delta"));
        assertTrue(anSse.contains("event: response.completed"));
        assertTrue(anSse.contains("\"function_call\""));
        assertEquals("RESPONSES", awaitUsage(anStream.request()).getString("apiSurface"));

        // Gemini streaming -> Responses SSE with 5D usage
        var gmStream = postJson("/v1/responses", new JsonObject()
                .put("model", "resp-gm")
                .put("stream", true)
                .put("input", "hi gemini"));
        assertEquals(200, gmStream.response().statusCode());
        assertTrue(gmStream.response().body().contains("event: response.completed"));
        JsonObject gmEvent = awaitUsage(gmStream.request());
        assertEquals(3L, gmEvent.getLong("inputTokens"));
        assertEquals(9L, gmEvent.getLong("outputTokens"));
        assertEquals(3L, gmEvent.getLong("reasoningTokens"));
        assertEquals(2L, gmEvent.getLong("cacheReadTokens"));

        // Pre-first-byte failover: Fast-Path OpenAI (502) -> Cross-Protocol Anthropic (200)
        var foRes = postJson("/v1/responses", new JsonObject()
                .put("model", "resp-failover")
                .put("input", "failover test"));
        assertEquals(200, foRes.response().statusCode(), foRes.response()::body);
        JsonObject foJson = new JsonObject(foRes.response().body());
        assertEquals("response", foJson.getString("object"));
        assertEquals("ANTHROPIC", awaitUsage(foRes.request()).getString("upstreamProtocol"));
    }

    @Test @Order(3) void audioSttPreservesBinaryAudioAvoidsDiskAndPersistsDuration() throws Exception {
        Path uploadDir = Path.of("file-uploads");
        long beforeTmpCount = countAudioTempFiles(uploadDir);

        String boundary = "----G63Boundary";
        byte[] part1 = buildMultipart("stt-sec", "verbose_json", boundary, "clip.wav", wavAudio);
        var resJson = postMultipart("/v1/audio/transcriptions", boundary, part1);
        assertEquals(200, resJson.response().statusCode(), resJson.response()::body);
        byte[] captured = seenRaw.get(reqId(resJson.request()));
        assertNotNull(captured);
        assertTrue(new String(captured, StandardCharsets.ISO_8859_1).contains("whisper-1-upstream"));
        assertFalse(new String(captured, StandardCharsets.ISO_8859_1).contains("stt-sec"));
        assertTrue(indexOfBytes(captured, wavAudio) > 0);
        JsonObject ev1 = awaitUsage(resJson.request());
        assertEquals("AUDIO_STT", ev1.getString("apiSurface"));
        assertEquals(1500, ev1.getInteger("audioDurationMs"));
        assertEquals("150000", ev1.getString("billedNanoUsd"));
        assertEquals("90000", ev1.getString("upstreamCostNanoUsd"));

        // response_format=text -> exact WAV PCM header calculation fallback
        byte[] part2 = buildMultipart("stt-sec", "text", boundary, "clip.wav", wavAudio);
        var resText = postMultipart("/v1/audio/transcriptions", boundary, part2);
        assertEquals(200, resText.response().statusCode());
        assertEquals("hello wav", resText.response().body());
        JsonObject ev2 = awaitUsage(resText.request());
        assertEquals(1500, ev2.getInteger("audioDurationMs"));
        assertFalse(ev2.getBoolean("usageEstimated"));

        // TOKEN pricing on AUDIO_STT
        byte[] part3 = buildMultipart("stt-token", "json", boundary, "clip.wav", wavAudio);
        var resToken = postMultipart("/v1/audio/transcriptions", boundary, part3);
        assertEquals(200, resToken.response().statusCode());
        JsonObject ev3 = awaitUsage(resToken.request());
        assertEquals(12L, ev3.getLong("inputTokens"));
        assertEquals(8L, ev3.getLong("outputTokens"));

        // Oversized (> 128 KiB configured in test) -> 413
        byte[] oversized = new byte[140_000];
        var res413 = postMultipart("/v1/audio/transcriptions", boundary, buildMultipart("stt-sec", "json", boundary, "big.wav", oversized));
        assertEquals(413, res413.response().statusCode());

        assertEquals(beforeTmpCount, countAudioTempFiles(uploadDir));
    }

    @Test @Order(4) void audioTtsStreamsBinaryCountsUtf8CodePointsAndFailoversKeys() throws Exception {
        String text = "你好世界🎙️"; // 4 CJK + 1 emoji (surrogate pair + FE0F) -> codePointCount = 6, UTF-16 length = 7
        int expectedCodePoints = text.codePointCount(0, text.length());
        assertEquals(6, expectedCodePoints);

        var ttsRes = postJsonBinary("/v1/audio/speech", new JsonObject()
                .put("model", "tts-chars")
                .put("voice", "alloy")
                .put("input", text));
        assertEquals(200, ttsRes.response().statusCode());
        assertEquals("audio/mpeg", ttsRes.response().headers().firstValue("Content-Type").orElse(""));
        assertArrayEquals(new byte[]{0x49, 0x44, 0x33, 0x01, 0x02, 0x03}, ttsRes.response().body());
        assertEquals(1, ttsPrimaryHits.get());
        assertEquals(1, ttsSecondaryHits.get());

        JsonObject ev = awaitUsage(ttsRes.request());
        assertEquals("AUDIO_TTS", ev.getString("apiSurface"));
        assertEquals(expectedCodePoints, ev.getInteger("inputCharCount"));
        assertEquals(ttsKey2, ev.getLong("providerKeyId"));
        // 6 * 15,000,000 / 1000 = 90,000; override 6 * 10,000,000 / 1000 = 60,000
        assertEquals("90000", ev.getString("billedNanoUsd"));
        assertEquals("60000", ev.getString("upstreamCostNanoUsd"));
        assertFalse(ev.getBoolean("usageEstimated"));

        // Flush ingestion & verify DB + ledger 3-way reconciliation
        eventually(() -> countRows("SELECT COUNT(*) FROM gw_usage_log WHERE api_surface='AUDIO_TTS' AND input_char_count=6") >= 1);
        assertTrue(await(ledger.reconciliation().reconcile("AI_GATEWAY")).balanced());
    }

    @Test @Order(5) void closedPoolZeroMysqlHotPathForResponsesSttAndTts() throws Exception {
        await(appPool.close());

        var respRes = postJson("/v1/responses", new JsonObject().put("model", "resp-fast").put("input", "no mysql"));
        assertEquals(200, respRes.response().statusCode());
        assertEquals("RESPONSES", awaitUsage(respRes.request()).getString("apiSurface"));

        String boundary = "----G63ClosedPool";
        var sttRes = postMultipart("/v1/audio/transcriptions", boundary,
                buildMultipart("stt-sec", "verbose_json", boundary, "clip.wav", wavAudio));
        assertEquals(200, sttRes.response().statusCode());
        assertEquals("AUDIO_STT", awaitUsage(sttRes.request()).getString("apiSurface"));

        var ttsRes = postJsonBinary("/v1/audio/speech", new JsonObject().put("model", "tts-chars").put("input", "语音"));
        assertEquals(200, ttsRes.response().statusCode());
        assertEquals(2, awaitUsage(ttsRes.request()).getInteger("inputCharCount"));
    }

    private void mockRequest(HttpServerRequest request) {
        String id = request.getHeader("X-Request-Id");
        upstreamCalls.incrementAndGet();
        request.bodyHandler(body -> {
            if (request.path().equals("/v1/audio/transcriptions")) {
                if (id != null) seenRaw.put(id, body.getBytes());
                String bodyStr = body.toString(StandardCharsets.ISO_8859_1);
                if (bodyStr.contains("gpt-4o-transcribe")) {
                    request.response().putHeader("Content-Type", "application/json")
                            .end(new JsonObject().put("text", "ok")
                                    .put("usage", new JsonObject().put("type", "tokens").put("input_tokens", 12).put("output_tokens", 8).put("total_tokens", 20))
                                    .encode());
                } else if (bodyStr.contains("\r\n\r\ntext\r\n")) {
                    request.response().putHeader("Content-Type", "text/plain").end("hello wav");
                } else {
                    request.response().putHeader("Content-Type", "application/json")
                            .end(new JsonObject().put("text", "hello").put("duration", 1.5).encode());
                }
                return;
            }
            JsonObject json = body.toJsonObject();
            if (id != null) seenJson.put(id, json.copy().put("_path", request.path()));
            String model = json.getString("model", "");
            if (request.path().equals("/v1/audio/speech")) {
                String auth = request.getHeader("Authorization");
                if ("Bearer tts-key-1".equals(auth)) {
                    ttsPrimaryHits.incrementAndGet();
                    request.response().setStatusCode(429).putHeader("Retry-After", "60").end("rate limited");
                    return;
                }
                ttsSecondaryHits.incrementAndGet();
                request.response().putHeader("Content-Type", "audio/mpeg").setChunked(true);
                request.response().write(Buffer.buffer(new byte[]{0x49, 0x44, 0x33}));
                request.response().end(Buffer.buffer(new byte[]{0x01, 0x02, 0x03}));
                return;
            }
            if ("oa-down".equals(model)) {
                request.response().setStatusCode(502).end("bad gateway");
                return;
            }
            if (request.path().equals("/v1/responses")) {
                if (Boolean.TRUE.equals(json.getBoolean("stream"))) {
                    request.response().putHeader("Content-Type", "text/event-stream").setChunked(true);
                    request.response().write("event: response.created\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"resp_s1\"}}\n\n");
                    request.response().write("event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n");
                    request.response().end("event: response.completed\ndata: " + new JsonObject()
                            .put("type", "response.completed")
                            .put("response", new JsonObject().put("id", "resp_s1").put("status", "completed")
                                    .put("usage", new JsonObject()
                                            .put("input_tokens", 35).put("output_tokens", 20).put("total_tokens", 55)
                                            .put("input_tokens_details", new JsonObject().put("cached_tokens", 10))
                                            .put("output_tokens_details", new JsonObject().put("reasoning_tokens", 5))))
                            .encode() + "\n\n");
                } else {
                    request.response().putHeader("Content-Type", "application/json").end(new JsonObject()
                            .put("id", "resp_u1").put("object", "response").put("status", "completed")
                            .put("usage", new JsonObject()
                                    .put("input_tokens", 80).put("output_tokens", 40).put("total_tokens", 120)
                                    .put("input_tokens_details", new JsonObject().put("cached_tokens", 20))
                                    .put("output_tokens_details", new JsonObject().put("reasoning_tokens", 10)))
                            .encode());
                }
                return;
            }
            if (request.path().equals("/v1/chat/completions")) {
                request.response().putHeader("Content-Type", "application/json").end(new JsonObject()
                        .put("id", "chatcmpl-legacy").put("model", model)
                        .put("choices", new JsonArray().add(new JsonObject()
                                .put("index", 0)
                                .put("message", new JsonObject().put("role", "assistant").put("content", "pong"))
                                .put("finish_reason", "stop")))
                        .put("usage", new JsonObject().put("prompt_tokens", 10).put("completion_tokens", 5).put("total_tokens", 15))
                        .encode());
                return;
            }
            if (request.path().equals("/v1/messages")) {
                if (Boolean.TRUE.equals(json.getBoolean("stream"))) {
                    request.response().putHeader("Content-Type", "text/event-stream").setChunked(true);
                    request.response().write("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}\n\n");
                    request.response().write("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n");
                    request.response().write("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"hmm\"}}\n\n");
                    request.response().write("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n");
                    request.response().write("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n");
                    request.response().write("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"done\"}}\n\n");
                    request.response().write("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":1}\n\n");
                    request.response().write("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"tool_use\",\"id\":\"call_an\",\"name\":\"lookup\",\"input\":{}}}\n\n");
                    request.response().write("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"k\\\":1}\"}}\n\n");
                    request.response().write("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":2}\n\n");
                    request.response().write("event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":12}}\n\n");
                    request.response().end("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
                } else {
                    request.response().putHeader("Content-Type", "application/json").end(new JsonObject()
                            .put("id", "msg_backup").put("model", model)
                            .put("content", new JsonArray().add(new JsonObject().put("type", "text").put("text", "backup ok")))
                            .put("stop_reason", "end_turn")
                            .put("usage", new JsonObject().put("input_tokens", 10).put("output_tokens", 4))
                            .encode());
                }
                return;
            }
            if (request.path().startsWith("/v1beta/models/")) {
                request.response().putHeader("Content-Type", "text/event-stream").setChunked(true);
                request.response().end("data: " + new JsonObject()
                        .put("candidates", new JsonArray().add(new JsonObject()
                                .put("index", 0)
                                .put("content", new JsonObject().put("role", "model")
                                        .put("parts", new JsonArray().add(new JsonObject().put("text", "hi from gemini"))))
                                .put("finishReason", "STOP")))
                        .put("usageMetadata", new JsonObject()
                                .put("promptTokenCount", 5).put("candidatesTokenCount", 9)
                                .put("thoughtsTokenCount", 3).put("cachedContentTokenCount", 2))
                        .encode() + "\n\n");
            }
        });
    }

    private int getStatus(String path, String bearer) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .header("Authorization", "Bearer " + bearer)
                .timeout(Duration.ofSeconds(5))
                .GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private Result<String> postJson(String path, JsonObject body) throws Exception {
        String id = UUID.randomUUID().toString();
        events.put(id, new CompletableFuture<>());
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .header("X-Request-Id", id)
                .header("Authorization", "Bearer " + KEY)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(body.encode())).build();
        return new Result<>(req, http.send(req, HttpResponse.BodyHandlers.ofString()));
    }

    private Result<byte[]> postJsonBinary(String path, JsonObject body) throws Exception {
        String id = UUID.randomUUID().toString();
        events.put(id, new CompletableFuture<>());
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .header("X-Request-Id", id)
                .header("Authorization", "Bearer " + KEY)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(body.encode())).build();
        return new Result<>(req, http.send(req, HttpResponse.BodyHandlers.ofByteArray()));
    }

    private Result<String> postMultipart(String path, String boundary, byte[] body) throws Exception {
        String id = UUID.randomUUID().toString();
        events.put(id, new CompletableFuture<>());
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .header("X-Request-Id", id)
                .header("Authorization", "Bearer " + KEY)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        return new Result<>(req, http.send(req, HttpResponse.BodyHandlers.ofString()));
    }

    private JsonObject awaitUsage(HttpRequest request) throws Exception {
        return events.get(reqId(request)).get(5, TimeUnit.SECONDS);
    }

    private static String reqId(HttpRequest request) {
        return request.headers().firstValue("X-Request-Id").orElseThrow();
    }

    private static byte[] buildMultipart(String model, String format, String boundary, String filename, byte[] fileBytes) {
        return Buffer.buffer()
                .appendString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n" + model + "\r\n")
                .appendString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"response_format\"\r\n\r\n" + format + "\r\n")
                .appendString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\nContent-Type: audio/wav\r\n\r\n")
                .appendBytes(fileBytes)
                .appendString("\r\n--" + boundary + "--\r\n")
                .getBytes();
    }

    private static long countAudioTempFiles(Path uploadDir) throws Exception {
        if (!Files.isDirectory(uploadDir)) return 0;
        try (var stream = Files.list(uploadDir)) {
            return stream.count();
        }
    }

    private long provider(String name, String protocol, boolean supportsResponsesApi, int timeoutMs, String apiKey) throws Exception {
        var encrypted = new GwCryptoService(MASTER).encrypt(apiKey);
        long pid = insert("""
                INSERT INTO gw_provider (name,protocol,base_url,default_headers_json,inject_stream_usage,
                    charge_on_safety_block,timeout_ms,enabled,supports_responses_api,api_key_ciphertext,
                    api_key_iv,api_key_key_version,api_key_masked,created_by,created_at,updated_at)
                VALUES (?,?,?,'{}',1,0,?,1,?,?,?,1,'********',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, name, protocol, "http://127.0.0.1:" + mock.actualPort(), timeoutMs,
                supportsResponsesApi ? 1 : 0, encrypted.ciphertext(), encrypted.iv());
        insertProviderKey(pid, "Default", apiKey, 10, 100);
        return pid;
    }

    private long insertProviderKey(long providerId, String label, String apiKey, int priority, int weight) throws Exception {
        var encrypted = new GwCryptoService(MASTER).encrypt(apiKey);
        return insert("""
                INSERT INTO gw_provider_key (provider_id,label,api_key_ciphertext,api_key_iv,api_key_key_version,
                    api_key_masked,weight,priority,enabled,created_at,updated_at)
                VALUES (?,?,?,?,1,'********',?,?,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, providerId, label, encrypted.ciphertext(), encrypted.iv(), weight, priority);
    }

    private long chatRoute(String model, JsonObject tiered) throws Exception {
        JsonObject pricingCfg = tiered == null ? null : new JsonObject().put("tieredPricing", tiered);
        return insert("""
                INSERT INTO gw_model_route (model_code,display_name,route_type,pricing_mode,default_max_tokens,
                    input_price_nano_usd,output_price_nano_usd,reasoning_price_nano_usd,cache_read_price_nano_usd,
                    cache_write_price_nano_usd,pricing_config_json,enabled,created_at,updated_at)
                VALUES (?,?,'CHAT','TOKEN',4096,1000000,2000000,3000000,250000,500000,?,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, model, model, pricingCfg);
    }

    private long chatStyleTokenRoute(String model, String routeType) throws Exception {
        return insert("""
                INSERT INTO gw_model_route (model_code,display_name,route_type,pricing_mode,default_max_tokens,
                    input_price_nano_usd,output_price_nano_usd,reasoning_price_nano_usd,cache_read_price_nano_usd,
                    cache_write_price_nano_usd,pricing_config_json,enabled,created_at,updated_at)
                VALUES (?,?,?,'TOKEN',NULL,1000000,2000000,3000000,0,0,NULL,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, model, model, routeType);
    }

    private long audioRoute(String model, String routeType, String pricingMode, String unitPriceNanoUsd) throws Exception {
        JsonObject cfg = new JsonObject().put("unitPriceNanoUsd", unitPriceNanoUsd).put("specMultipliers", new JsonArray());
        return insert("""
                INSERT INTO gw_model_route (model_code,display_name,route_type,pricing_mode,default_max_tokens,
                    input_price_nano_usd,output_price_nano_usd,reasoning_price_nano_usd,cache_read_price_nano_usd,
                    cache_write_price_nano_usd,pricing_config_json,enabled,created_at,updated_at)
                VALUES (?,?,?,?,NULL,0,0,0,0,0,?,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, model, model, routeType, pricingMode, cfg);
    }

    private void target(long routeId, long providerId, String upstreamModel, int priority, JsonObject override) throws Exception {
        insert("""
                INSERT INTO gw_route_target (route_id,provider_id,upstream_model,weight,priority,
                    upstream_pricing_override_json,enabled,created_at,updated_at)
                VALUES (?,?,?,100,?,?,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, routeId, providerId, upstreamModel, priority, override);
    }

    private void issueVirtualKey() throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(KEY.getBytes(StandardCharsets.UTF_8)));
        insert("""
                INSERT INTO gw_virtual_key (key_hash,key_prefix,key_type,owner_user_id,dept_id,name,
                    allowed_models_json,rpm_limit,tpm_limit,max_concurrent_jobs,monthly_quota_nano_usd,total_quota_nano_usd,
                    status,created_by,created_at,updated_at)
                VALUES (?,'sk-hub-','SERVICE',1,1,'g63-key','[]',NULL,NULL,NULL,NULL,NULL,'ACTIVE',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, hash);
    }

    private long insert(String sql, Object... args) throws Exception {
        return await(env.setup.preparedQuery(sql).execute(Tuple.from(args))).property(MySQLClient.LAST_INSERTED_ID);
    }

    private long rowId(String sql, Object... args) throws Exception {
        return await(env.setup.preparedQuery(sql).execute(Tuple.from(args))).iterator().next().getLong(0);
    }

    private long countRows(String sql) throws Exception {
        return await(env.setup.query(sql).execute()).iterator().next().getLong(0);
    }

    private static void eventually(CheckedCondition cond) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < until) {
            if (cond.isTrue()) return;
            Thread.sleep(100);
        }
        fail("Condition not satisfied in time");
    }

    private static byte[] wavPcm(int sampleRate, int channels, int bitsPerSample, int sampleCount) {
        int dataSize = sampleCount * channels * (bitsPerSample / 8);
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int blockAlign = channels * (bitsPerSample / 8);
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) channels);
        buf.putInt(sampleRate);
        buf.putInt(byteRate);
        buf.putShort((short) blockAlign);
        buf.putShort((short) bitsPerSample);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        return buf.array();
    }

    private static int indexOfBytes(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    @FunctionalInterface private interface CheckedCondition { boolean isTrue() throws Exception; }
    private record Result<T>(HttpRequest request, HttpResponse<T> response) {}
}
