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
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
final class GatewayCrossProtocolHttpTest {
    private static final String MASTER = TestEnvironment.randomGatewayMasterKey();
    private static final String KEY = "sk-hub-cross-protocol-test";
    private static final String UPSTREAM_KEY = "mock-cross-secret";
    private static final String OA = "/v1/chat/completions";
    private static final String AN = "/v1/messages";

    @TempDir static Path artifacts;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final Map<String, CompletableFuture<JsonObject>> events = new ConcurrentHashMap<>();
    private final Map<String, JsonObject> seen = new ConcurrentHashMap<>();
    private final AtomicInteger duplicates = new AtomicInteger();
    private final CountDownLatch cancelObserved = new CountDownLatch(1);

    private TestEnvironment env;
    private HttpServer mock;
    private Pool appPool;

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        mock = await(env.vertx.createHttpServer().requestHandler(this::mockRequest).listen(0, "127.0.0.1"));

        long oa = provider("oa", "OPENAI", 3000);
        long an = provider("an", "ANTHROPIC", 3000);
        long gm = provider("gm", "GEMINI", 3000);
        long anFail = provider("an-fail", "ANTHROPIC", 1500);
        long oaFail = provider("oa-fail", "OPENAI", 1500);
        long anCancel = provider("an-cancel", "ANTHROPIC", 3000);

        var override = new JsonObject().put("outputPriceNanoUsdPerMillionTokens", "3000000");
        target(route("to-oa", "CHAT"), oa, "oa-model", 1, override);
        target(route("to-an", "CHAT"), an, "an-model", 1, override);
        target(route("to-gm", "CHAT"), gm, "gm-model", 1, override);

        target(route("emb-to-gm", "EMBEDDING"), gm, "gm-embed", 1, null);
        target(route("emb-to-oa", "EMBEDDING"), oa, "oa-embed", 1, null);
        long embSkipAn = route("emb-skip-an", "EMBEDDING");
        target(embSkipAn, an, "an-never", 1, null);
        target(embSkipAn, gm, "gm-embed", 2, null);
        target(route("emb-only-an", "EMBEDDING"), an, "an-only", 1, null);

        target(route("img-to-gm", "IMAGE"), gm, "gm-image", 1, null);

        long failoverCross = route("failover-cross", "CHAT");
        target(failoverCross, anFail, "an-down", 1, null);
        target(failoverCross, gm, "gm-backup", 2, null);

        long failoverFastToCross = route("failover-fast-cross", "CHAT");
        target(failoverFastToCross, oaFail, "oa-down", 1, null);
        target(failoverFastToCross, an, "an-backup", 2, null);

        target(route("cross-cancel", "CHAT"), anCancel, "an-cancel", 1, null);

        key(KEY);

        var ledgerRef = new java.util.concurrent.atomic.AtomicReference<LedgerFacade>();
        var fixture = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appPool = context.getService(Pool.class).orElseThrow();
                ledgerRef.set(context.getService(LedgerFacade.class).orElseThrow());
                EventBus bus = context.getService(Vertx.class).orElseThrow().eventBus();
                bus.<JsonObject>consumer(UsageRecordEvent.ADDRESS, message -> {
                    var future = events.get(message.body().getString("requestId"));
                    if (future != null && !future.complete(message.body())) duplicates.incrementAndGet();
                });
            }
        };
        env.application = await(Main.start(env.config(env.port, false, Map.of(
                "APP_LEDGER_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER,
                "APP_AI_GATEWAY_EXTENSION_SNAPSHOT_REFRESH_MS", "200"
        )), List.of(new LedgerAdminExtension(), new AiGatewayExtension(), fixture)));
        await(new GwLedgerBridge(ledgerRef.get()).grantDept(1, YearMonth.now(ZoneOffset.UTC),
                1_000_000_000L, "g3-cross-protocol-budget"));
        await(env.redis.send(Request.cmd(Command.INCR).arg(env.prefix + "gw:epoch")));

        // Wait for gateway snapshot to become ready with funded budget.
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < until) {
            if (post(OA, oaChat("to-oa", false)).response().statusCode() == 200) {
                return;
            }
            Thread.sleep(100);
        }
        fail("Gateway did not become ready");
    }

    @AfterAll void stop() throws Exception {
        try {
            if (mock != null) await(mock.close());
        } finally {
            if (env != null) env.close();
        }
        assertEquals(0, duplicates.get());
    }

    @Test @Order(1) void allSixCrossProtocolPairsWorkForUnaryAndStreaming() throws Exception {
        // 1. OpenAI -> Anthropic (unary + stream)
        var oaToAn = post(OA, oaChat("to-an", false));
        assertEquals(200, oaToAn.response().statusCode(), oaToAn.response()::body);
        JsonObject oaToAnJson = new JsonObject(oaToAn.response().body());
        assertEquals("hello from anthropic", oaToAnJson.getJsonArray("choices").getJsonObject(0).getJsonObject("message").getString("content"));
        assertTranscodedEvent(usage(oaToAn.request()), "OPENAI", "ANTHROPIC", 10, 20, 0, 2, 3, 68);

        var oaToAnSse = post(OA, oaChat("to-an", true));
        assertEquals(200, oaToAnSse.response().statusCode());
        assertTrue(oaToAnSse.response().body().contains("hello "));
        assertTrue(oaToAnSse.response().body().contains("data: [DONE]"));
        assertTranscodedEvent(usage(oaToAnSse.request()), "OPENAI", "ANTHROPIC", 11, 8, 0, 4, 3, 51);

        // 2. OpenAI -> Gemini (unary + stream)
        var oaToGm = post(OA, oaChat("to-gm", false));
        assertEquals(200, oaToGm.response().statusCode());
        assertEquals("hello from gemini", new JsonObject(oaToGm.response().body())
                .getJsonArray("choices").getJsonObject(0).getJsonObject("message").getString("content"));
        assertTranscodedEvent(usage(oaToGm.request()), "OPENAI", "GEMINI", 3, 9, 3, 2, 0, 33);

        var oaToGmSse = post(OA, oaChat("to-gm", true));
        assertEquals(200, oaToGmSse.response().statusCode());
        assertTrue(oaToGmSse.response().body().contains("hello "));
        assertTrue(oaToGmSse.response().body().contains("data: [DONE]"));
        assertTranscodedEvent(usage(oaToGmSse.request()), "OPENAI", "GEMINI", 3, 9, 3, 2, 0, 33);

        // 3. Anthropic -> OpenAI (unary + stream)
        var anToOa = post(AN, anChat("to-oa", false));
        assertEquals(200, anToOa.response().statusCode());
        assertEquals("hello from openai", new JsonObject(anToOa.response().body())
                .getJsonArray("content").getJsonObject(0).getString("text"));
        assertTranscodedEvent(usage(anToOa.request()), "ANTHROPIC", "OPENAI", 5, 11, 1, 2, 0, 35);

        var anToOaSse = post(AN, anChat("to-oa", true));
        assertEquals(200, anToOaSse.response().statusCode());
        assertTrue(anToOaSse.response().body().contains("event: message_start"));
        assertTrue(anToOaSse.response().body().contains("event: message_stop"));
        assertTranscodedEvent(usage(anToOaSse.request()), "ANTHROPIC", "OPENAI", 6, 17, 3, 4, 0, 58);

        // 4. Anthropic -> Gemini (unary + stream)
        var anToGm = post(AN, anChat("to-gm", false));
        assertEquals(200, anToGm.response().statusCode());
        assertEquals("hello from gemini", new JsonObject(anToGm.response().body())
                .getJsonArray("content").getJsonObject(0).getString("text"));
        assertTranscodedEvent(usage(anToGm.request()), "ANTHROPIC", "GEMINI", 3, 9, 3, 2, 0, 33);

        var anToGmSse = post(AN, anChat("to-gm", true));
        assertEquals(200, anToGmSse.response().statusCode());
        assertTrue(anToGmSse.response().body().contains("event: content_block_delta"));
        assertTrue(anToGmSse.response().body().contains("event: message_stop"));
        assertTranscodedEvent(usage(anToGmSse.request()), "ANTHROPIC", "GEMINI", 3, 9, 3, 2, 0, 33);

        // 5. Gemini -> OpenAI (unary + alt=sse + JSON array stream)
        var gmToOa = post("/v1beta/models/to-oa:generateContent", gmChat());
        assertEquals(200, gmToOa.response().statusCode());
        assertEquals("hello from openai", new JsonObject(gmToOa.response().body())
                .getJsonArray("candidates").getJsonObject(0).getJsonObject("content")
                .getJsonArray("parts").getJsonObject(0).getString("text"));
        assertTranscodedEvent(usage(gmToOa.request()), "GEMINI", "OPENAI", 5, 11, 1, 2, 0, 35);

        var gmToOaSse = post("/v1beta/models/to-oa:streamGenerateContent?alt=sse", gmChat());
        assertEquals(200, gmToOaSse.response().statusCode());
        assertTrue(gmToOaSse.response().body().contains("data: {\"candidates\""));
        assertTranscodedEvent(usage(gmToOaSse.request()), "GEMINI", "OPENAI", 6, 17, 3, 4, 0, 58);

        var gmToOaArr = post("/v1beta/models/to-oa:streamGenerateContent", gmChat());
        assertEquals(200, gmToOaArr.response().statusCode());
        JsonArray arr1 = new JsonArray(gmToOaArr.response().body());
        assertFalse(arr1.isEmpty());
        assertTranscodedEvent(usage(gmToOaArr.request()), "GEMINI", "OPENAI", 6, 17, 3, 4, 0, 58);

        // 6. Gemini -> Anthropic (unary + alt=sse + JSON array stream)
        var gmToAn = post("/v1beta/models/to-an:generateContent", gmChat());
        assertEquals(200, gmToAn.response().statusCode());
        assertEquals("hello from anthropic", new JsonObject(gmToAn.response().body())
                .getJsonArray("candidates").getJsonObject(0).getJsonObject("content")
                .getJsonArray("parts").getJsonObject(0).getString("text"));
        assertTranscodedEvent(usage(gmToAn.request()), "GEMINI", "ANTHROPIC", 10, 20, 0, 2, 3, 68);

        var gmToAnSse = post("/v1beta/models/to-an:streamGenerateContent?alt=sse", gmChat());
        assertEquals(200, gmToAnSse.response().statusCode());
        assertTrue(gmToAnSse.response().body().contains("data: {\"candidates\""));
        assertTranscodedEvent(usage(gmToAnSse.request()), "GEMINI", "ANTHROPIC", 11, 8, 0, 4, 3, 51);

        var gmToAnArr = post("/v1beta/models/to-an:streamGenerateContent", gmChat());
        assertEquals(200, gmToAnArr.response().statusCode());
        JsonArray arr2 = new JsonArray(gmToAnArr.response().body());
        assertFalse(arr2.isEmpty());
        assertTranscodedEvent(usage(gmToAnArr.request()), "GEMINI", "ANTHROPIC", 11, 8, 0, 4, 3, 51);
    }

    @Test @Order(2) void supportsStreamingToolCallingAndThinkingAcrossProtocols() throws Exception {
        var oaToolReq = new JsonObject().put("model", "to-an").put("stream", true)
                .put("tools", new JsonArray().add(new JsonObject().put("type", "function")
                        .put("function", new JsonObject().put("name", "get_weather").put("parameters", new JsonObject()))))
                .put("messages", new JsonArray()
                        .add(new JsonObject().put("role", "user").put("content", "weather in SH?"))
                        .add(new JsonObject().put("role", "assistant").put("content", "").put("tool_calls", new JsonArray()
                                .add(new JsonObject().put("id", "c1").put("type", "function")
                                        .put("function", new JsonObject().put("name", "get_weather").put("arguments", "{\"city\":\"SH\"}")))))
                        .add(new JsonObject().put("role", "tool").put("tool_call_id", "c1").put("content", "25C")));
        // OpenAI -> Anthropic
        var r1 = post(OA, oaToolReq);
        assertEquals(200, r1.response().statusCode());
        assertTrue(r1.response().body().contains("reasoning_content"));
        assertTrue(r1.response().body().contains("\"tool_calls\""));

        // OpenAI -> Gemini
        var r2 = post(OA, oaToolReq.copy().put("model", "to-gm"));
        assertEquals(200, r2.response().statusCode());
        assertTrue(r2.response().body().contains("reasoning_content"));
        assertTrue(r2.response().body().contains("get_weather"));

        // Anthropic -> Gemini
        var anToolReq = anChat("to-gm", true).put("tools", new JsonArray()
                .add(new JsonObject().put("name", "get_weather").put("input_schema", new JsonObject())));
        var r3 = post(AN, anToolReq);
        assertEquals(200, r3.response().statusCode());
        assertTrue(r3.response().body().contains("thinking_delta"));
        assertTrue(r3.response().body().contains("\"type\":\"tool_use\""));

        // Gemini -> OpenAI
        var gmToolReq = gmChat().put("tools", new JsonArray().add(new JsonObject()
                .put("functionDeclarations", new JsonArray().add(new JsonObject().put("name", "get_weather")))));
        var r4 = post("/v1beta/models/to-oa:streamGenerateContent?alt=sse", gmToolReq);
        assertEquals(200, r4.response().statusCode());
        assertTrue(r4.response().body().contains("\"thought\":true"));
        assertTrue(r4.response().body().contains("functionCall"));
    }

    @Test @Order(3) void supportsBase64MultimodalBidirectionalEmbeddingsAndImages() throws Exception {
        // Base64 Image: OpenAI -> Anthropic & OpenAI -> Gemini
        var imgChat = new JsonObject().put("model", "to-an").put("stream", false).put("messages", new JsonArray()
                .add(new JsonObject().put("role", "user").put("content", new JsonArray()
                        .add(new JsonObject().put("type", "text").put("text", "describe"))
                        .add(new JsonObject().put("type", "image_url").put("image_url",
                                new JsonObject().put("url", "data:image/png;base64,AQID"))))));
        var rAn = post(OA, imgChat);
        assertEquals(200, rAn.response().statusCode());
        JsonObject seenAn = seen.get(id(rAn.request()));
        assertEquals("AQID", seenAn.getJsonObject("body").getJsonArray("messages").getJsonObject(0)
                .getJsonArray("content").getJsonObject(1).getJsonObject("source").getString("data"));

        var rGm = post(OA, imgChat.copy().put("model", "to-gm"));
        assertEquals(200, rGm.response().statusCode());
        JsonObject seenGm = seen.get(id(rGm.request()));
        assertEquals("AQID", seenGm.getJsonObject("body").getJsonArray("contents").getJsonObject(0)
                .getJsonArray("parts").getJsonObject(1).getJsonObject("inlineData").getString("data"));
        assertNull(seenGm.getString("queryKey"));
        assertEquals(UPSTREAM_KEY, seenGm.getString("googleKey"));

        // Bidirectional Embeddings
        var oaEmb = post("/v1/embeddings", new JsonObject().put("model", "emb-to-gm").put("input", "hello"));
        assertEquals(200, oaEmb.response().statusCode());
        assertEquals(3, new JsonObject(oaEmb.response().body()).getJsonArray("data").getJsonObject(0)
                .getJsonArray("embedding").size());
        assertTrue(usage(oaEmb.request()).getBoolean("transcoded"));

        var gmEmb = post("/v1beta/models/emb-to-oa:embedContent", new JsonObject().put("content",
                new JsonObject().put("parts", new JsonArray().add(new JsonObject().put("text", "hello")))));
        assertEquals(200, gmEmb.response().statusCode());
        assertEquals(3, new JsonObject(gmEmb.response().body()).getJsonObject("embedding").getJsonArray("values").size());
        assertTrue(usage(gmEmb.request()).getBoolean("transcoded"));

        // Embedding skips Anthropic when Gemini exists, and returns clear 400 when only Anthropic exists
        var skipAn = post("/v1/embeddings", new JsonObject().put("model", "emb-skip-an").put("input", "hello"));
        assertEquals(200, skipAn.response().statusCode());
        assertEquals("GEMINI", usage(skipAn.request()).getString("upstreamProtocol"));

        var onlyAn = post("/v1/embeddings", new JsonObject().put("model", "emb-only-an").put("input", "hello"));
        assertEquals(400, onlyAn.response().statusCode());
        assertEquals("UNSUPPORTED_TARGET_PROTOCOL",
                new JsonObject(onlyAn.response().body()).getJsonObject("error").getString("code"));

        // Sync Image Generation: OpenAI -> Gemini with size:quality billing
        var imgGen = post("/v1/images/generations", new JsonObject().put("model", "img-to-gm")
                .put("prompt", "a cat").put("n", 2).put("size", "1024x1024").put("quality", "hd"));
        assertEquals(200, imgGen.response().statusCode());
        JsonObject imgJson = new JsonObject(imgGen.response().body());
        assertEquals(2, imgJson.getJsonArray("data").size());
        assertEquals("base64-img-1", imgJson.getJsonArray("data").getJsonObject(0).getString("b64_json"));
        JsonObject imgUsage = usage(imgGen.request());
        assertTrue(imgUsage.getBoolean("transcoded"));
        assertEquals("250", imgUsage.getString("billedNanoUsd"));
    }

    @Test @Order(4) void supportsHeterogeneousFailoverCancelAndClosedSqlPool() throws Exception {
        // 1. Cross-protocol Failover: OpenAI -> Anthropic (503) -> Gemini (200)
        var f1 = post(OA, oaChat("failover-cross", true));
        assertEquals(200, f1.response().statusCode());
        assertTrue(f1.response().body().contains("hello "));
        JsonObject e1 = usage(f1.request());
        assertEquals("OPENAI", e1.getString("inboundProtocol"));
        assertEquals("GEMINI", e1.getString("upstreamProtocol"));
        assertTrue(e1.getBoolean("transcoded"));

        // 2. Fast-path -> Cross-protocol Failover: OpenAI -> OpenAI (503) -> Anthropic (200)
        var f2 = post(OA, oaChat("failover-fast-cross", true));
        assertEquals(200, f2.response().statusCode());
        assertTrue(f2.response().body().contains("hello "));
        JsonObject e2 = usage(f2.request());
        assertEquals("OPENAI", e2.getString("inboundProtocol"));
        assertEquals("ANTHROPIC", e2.getString("upstreamProtocol"));
        assertTrue(e2.getBoolean("transcoded"));

        // 3. Client disconnect cancels upstream and publishes 1 event with transcoded=true
        String cancelId = UUID.randomUUID().toString();
        events.put(cancelId, new CompletableFuture<>());
        var cancelReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + OA))
                .header("Authorization", "Bearer " + KEY).header("X-Request-Id", cancelId)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(oaChat("cross-cancel", true).encode())).build();
        HttpResponse<InputStream> stream = http.send(cancelReq, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, stream.statusCode());
        byte[] buf = new byte[128];
        assertTrue(stream.body().read(buf) > 0);
        stream.body().close();
        assertTrue(cancelObserved.await(4, TimeUnit.SECONDS));
        JsonObject cancelEvent = events.get(cancelId).get(4, TimeUnit.SECONDS);
        assertEquals(499, cancelEvent.getInteger("statusCode"));
        assertTrue(cancelEvent.getBoolean("transcoded"));

        // 4. Closed SQL pool still serves cross-protocol streaming
        await(appPool.close());
        var closedPool = post(OA, oaChat("to-gm", true));
        assertEquals(200, closedPool.response().statusCode());
        assertTrue(usage(closedPool.request()).getBoolean("transcoded"));
    }

    private void mockRequest(HttpServerRequest request) {
        request.body().onSuccess(buffer -> {
            JsonObject payload = buffer.toJsonObject();
            String trace = request.getHeader("X-Request-Id");
            seen.put(trace, new JsonObject().put("uri", request.uri()).put("body", payload)
                    .put("googleKey", request.getHeader("x-goog-api-key"))
                    .put("queryKey", request.getParam("key")));
            var response = request.response();
            String path = request.path();

            if (path.startsWith("/an-fail/") || path.startsWith("/oa-fail/")) {
                response.setStatusCode(503).end("unavailable");
                return;
            }
            if (path.startsWith("/an-cancel/")) {
                response.closeHandler(ignored -> cancelObserved.countDown()).setChunked(true)
                        .putHeader("content-type", "text/event-stream")
                        .write("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"usage\":{\"input_tokens\":5}}}\n\n"
                                + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                                + "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"partial\"}}\n\n");
                return;
            }

            boolean hasTools = payload.containsKey("tools");
            if (path.startsWith("/an/")) {
                if (payload.getBoolean("stream", false)) {
                    StringBuilder sse = new StringBuilder();
                    sse.append("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"usage\":{\"input_tokens\":11,\"cache_read_input_tokens\":4,\"cache_creation_input_tokens\":3}}}\n\n");
                    if (hasTools) {
                        sse.append("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\n\n")
                                .append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"ponder\"}}\n\n")
                                .append("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
                                .append("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"c_an\",\"name\":\"get_weather\",\"input\":{}}}\n\n")
                                .append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"city\\\":\\\"SH\\\"}\"}}\n\n")
                                .append("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":1}\n\n")
                                .append("event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":8}}\n\n");
                    } else {
                        sse.append("event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n")
                                .append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"hello \"}}\n\n")
                                .append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"anthropic\"}}\n\n")
                                .append("event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
                                .append("event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":8}}\n\n");
                    }
                    sse.append("event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
                    fragmented(request, "text/event-stream", sse.toString());
                } else {
                    json(request, "{\"id\":\"m1\",\"content\":[{\"type\":\"text\",\"text\":\"hello from anthropic\"}],\"stop_reason\":\"end_turn\",\"usage\":{\"input_tokens\":10,\"output_tokens\":20,\"cache_read_input_tokens\":2,\"cache_creation_input_tokens\":3}}");
                }
            } else if (path.startsWith("/gm/")) {
                if (path.endsWith(":embedContent")) {
                    json(request, "{\"embedding\":{\"values\":[0.1,0.2,0.3]},\"usageMetadata\":{\"promptTokenCount\":6}}");
                } else if (payload.getJsonObject("generationConfig", new JsonObject()).containsKey("responseModalities")) {
                    json(request, "{\"candidates\":[{\"content\":{\"parts\":[{\"inlineData\":{\"mimeType\":\"image/png\",\"data\":\"base64-img-1\"}},{\"inlineData\":{\"mimeType\":\"image/png\",\"data\":\"base64-img-2\"}}]}}]}");
                } else if ("sse".equals(request.getParam("alt"))) {
                    String sse = hasTools
                            ? "data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"ponder\"},{\"functionCall\":{\"name\":\"get_weather\",\"args\":{\"city\":\"SH\"}}}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":9,\"thoughtsTokenCount\":3,\"cachedContentTokenCount\":2}}\n\n"
                            : "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hello \"}]}}],\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":1}}\n\ndata: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"gemini\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":9,\"thoughtsTokenCount\":3,\"cachedContentTokenCount\":2}}\n\n";
                    fragmented(request, "text/event-stream", sse);
                } else {
                    json(request, "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hello from gemini\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":5,\"candidatesTokenCount\":9,\"thoughtsTokenCount\":3,\"cachedContentTokenCount\":2}}");
                }
            } else if (path.startsWith("/oa/")) {
                if (path.endsWith("/v1/embeddings")) {
                    json(request, "{\"data\":[{\"embedding\":[0.4,0.5,0.6]}],\"usage\":{\"prompt_tokens\":8}}");
                } else if (payload.getBoolean("stream", false)) {
                    String sse = hasTools
                            ? "data: {\"id\":\"c1\",\"model\":\"oa-model\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"ponder\"}}]}\n\ndata: {\"id\":\"c1\",\"model\":\"oa-model\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_oa\",\"type\":\"function\",\"function\":{\"name\":\"get_weather\",\"arguments\":\"{\\\"city\\\":\\\"SH\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: {\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":20,\"completion_tokens_details\":{\"reasoning_tokens\":3},\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\ndata: [DONE]\n\n"
                            : "data: {\"id\":\"c1\",\"model\":\"oa-model\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hello \"}}]}\n\ndata: {\"id\":\"c1\",\"model\":\"oa-model\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"openai\"},\"finish_reason\":\"stop\"}]}\n\ndata: {\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":20,\"completion_tokens_details\":{\"reasoning_tokens\":3},\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\ndata: [DONE]\n\n";
                    fragmented(request, "text/event-stream", sse);
                } else {
                    json(request, "{\"id\":\"c1\",\"model\":\"oa-model\",\"choices\":[{\"message\":{\"content\":\"hello from openai\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":12,\"completion_tokens_details\":{\"reasoning_tokens\":1},\"prompt_tokens_details\":{\"cached_tokens\":2}}}");
                }
            }
        });
    }

    private void fragmented(HttpServerRequest request, String type, String content) {
        int split = Math.min(19, content.length());
        request.response().setChunked(true).putHeader("content-type", type).write(content.substring(0, split));
        env.vertx.setTimer(15, ignored -> request.response().end(content.substring(split)));
    }

    private static void json(HttpServerRequest request, String data) {
        request.response().putHeader("content-type", "application/json").end(data);
    }

    private static void assertTranscodedEvent(JsonObject event, String inbound, String upstream,
                                              long in, long out, long reasoning, long cacheRead, long cacheWrite, long billed) {
        assertTrue(event.getBoolean("transcoded"));
        assertEquals(inbound, event.getString("inboundProtocol"));
        assertEquals(upstream, event.getString("upstreamProtocol"));
        assertNotNull(event.getLong("ttftMs"));
        assertEquals(List.of(in, out, reasoning, cacheRead, cacheWrite),
                List.of(event.getLong("inputTokens"), event.getLong("outputTokens"), event.getLong("reasoningTokens"),
                        event.getLong("cacheReadTokens"), event.getLong("cacheWriteTokens")));
        assertEquals(Long.toString(billed), event.getString("billedNanoUsd"));
    }

    private static JsonObject oaChat(String model, boolean stream) {
        return new JsonObject().put("model", model).put("stream", stream)
                .put("messages", new JsonArray().add(new JsonObject().put("role", "user").put("content", "hi")));
    }

    private static JsonObject anChat(String model, boolean stream) {
        return new JsonObject().put("model", model).put("stream", stream).put("max_tokens", 100)
                .put("messages", new JsonArray().add(new JsonObject().put("role", "user").put("content", "hi")));
    }

    private static JsonObject gmChat() {
        return new JsonObject().put("contents", new JsonArray()
                .add(new JsonObject().put("role", "user").put("parts", new JsonArray().add(new JsonObject().put("text", "hi")))));
    }

    private Result post(String path, JsonObject body) throws Exception {
        String id = UUID.randomUUID().toString();
        events.put(id, new CompletableFuture<>());
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .header("Authorization", "Bearer " + KEY).header("X-Request-Id", id)
                .header("Content-Type", "application/json").timeout(Duration.ofSeconds(8))
                .POST(HttpRequest.BodyPublishers.ofString(body.encode())).build();
        return new Result(req, http.send(req, HttpResponse.BodyHandlers.ofString()));
    }

    private JsonObject usage(HttpRequest request) throws Exception {
        return events.get(id(request)).get(4, TimeUnit.SECONDS);
    }

    private static String id(HttpRequest request) { return request.headers().firstValue("X-Request-Id").orElseThrow(); }

    private long provider(String name, String protocol, int timeout) throws Exception {
        var encrypted = new GwCryptoService(MASTER).encrypt(UPSTREAM_KEY);
        return insert("""
                INSERT INTO gw_provider (name,protocol,base_url,api_key_ciphertext,api_key_iv,api_key_masked,
                 default_headers_json,timeout_ms,created_at,updated_at)
                VALUES (?,?,?,?,?,'***',?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, name, protocol, "http://127.0.0.1:" + mock.actualPort() + "/" + name,
                encrypted.ciphertext(), encrypted.iv(), new JsonObject(), timeout);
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
        await(env.setup.preparedQuery("""
                INSERT INTO gw_route_target (route_id,provider_id,upstream_model,priority,upstream_pricing_override_json,
                 created_at,updated_at) VALUES (?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """).execute(Tuple.from(new Object[]{route, provider, model, priority, price})));
    }

    private void key(String secret) throws Exception {
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
        insert("""
                INSERT INTO gw_virtual_key (name,key_type,key_hash,key_prefix,owner_user_id,dept_id,allowed_models_json,
                 rpm_limit,tpm_limit,status,created_at,updated_at)
                VALUES (?,'SERVICE',?,'sk-hub-',1,1,?,NULL,NULL,'ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, secret.substring(7), hash, new JsonArray());
    }

    private long insert(String query, Object... params) throws Exception {
        return await(env.setup.preparedQuery(query).execute(Tuple.from(params))).property(MySQLClient.LAST_INSERTED_ID);
    }

    private record Result(HttpRequest request, HttpResponse<String> response) {}
}
