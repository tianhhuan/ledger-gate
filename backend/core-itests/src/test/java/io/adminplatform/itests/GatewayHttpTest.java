package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.UserLifecycle;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.adminplatform.http.Contract;
import io.ledger.core.LedgerFacade;
import io.ledger.core.command.CreateHoldCommand;
import io.ledger.core.command.EntryCommand;
import io.ledger.core.command.PostTxCommand;
import io.ledger.core.model.Direction;
import io.ledger.core.model.TxType;
import io.vertx.core.Vertx;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.mindrot.jbcrypt.BCrypt;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
final class GatewayHttpTest {
    private static final String API = "/api/v1";
    private static final String GW = API + "/gw";
    private static final String MASTER_KEY = TestEnvironment.randomGatewayMasterKey();
    private static final String CREDENTIAL = "mock-upstream-credential";
    private static final String LEDGER = "AI_GATEWAY";
    private static final String BASE_BUDGET = "9007199254740993123";
    private static final String REVOKE_SECONDARY = "gwRevokeSecondaryVirtualKey";
    private static final Map<String, String> GATEWAY_CONFIG = Map.of(
            "APP_AI_GATEWAY_EXTENSION_ENABLED", "true",
            "APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER_KEY,
            "HTTP_TIMEOUT_MS", "20000", "MYSQL_POOL_SIZE", "1");
    private static final List<String> LIMIT_COLUMNS = List.of(
            "rpm_limit", "tpm_limit", "max_concurrent_jobs", "monthly_quota_nano_usd", "total_quota_nano_usd");
    private static final List<String> LIMIT_FIELDS = List.of(
            "rpmLimit", "tpmLimit", "maxConcurrentJobs", "monthlyQuotaNanoUsd", "totalQuotaNanoUsd");

    private final Contract contract = new Contract();
    private final Map<String, Contract.Operation> operations = contract.operations().stream()
            .filter(op -> op.module().equals("gw") && op.path().matches("/api/v1/gw/(providers|routes|keys|budgets)(/.*)?"))
            .collect(Collectors.toMap(Contract.Operation::id, op -> op));
    private final Set<String> covered = new HashSet<>();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final LinkedBlockingQueue<JsonObject> lifecycleEvents = new LinkedBlockingQueue<>();
    private final String password = UUID.randomUUID().toString();
    @TempDir static Path artifacts;
    private TestEnvironment env;
    private LedgerFacade ledger;
    private String admin;

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        execute("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");
        var observer = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                ledger = context.getService(LedgerFacade.class).orElseThrow();
                context.getService(Vertx.class).orElseThrow().eventBus()
                        .<JsonObject>consumer(UserLifecycle.ADDRESS, event -> lifecycleEvents.add(event.body()));
            }
        };
        var config = new java.util.HashMap<>(GATEWAY_CONFIG);
        config.put("APP_LEDGER_EXTENSION_ENABLED", "true");
        env.application = await(Main.start(env.config(env.port, false, config),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), observer)));
        admin = login("admin", env.seedPassword);
    }

    @AfterAll void stop() throws Exception {
        if (env != null) env.close();
        if (admin != null) {
            assertEquals(31, operations.size());
            assertEquals(operations.keySet(), covered, "Gateway operations with a successful contract-validated HTTP response");
        }
    }

    @Test void secondaryKeyContract() throws Exception {
        var key = ok("gwCreateKey", "/keys", keyBody("PERSONAL", "1", "1", "secondary-contract"));
        String revoke = GW + "/keys/" + key.getString("id") + "/revoke-secondary";
        assertEquals("UNAUTHORIZED", error(401, call("POST", revoke, null, null)).getString("errorCode"));
        assertFalse(ok(REVOKE_SECONDARY, "/keys/" + key.getString("id") + "/revoke-secondary", null).getBoolean("secondaryKeyActive"));
        assertStatus(404, call("POST", GW + "/keys/99999999/revoke-secondary", null, admin));

        String rotate = GW + "/keys/99999999/rotate";
        for (int grace : List.of(-1, 604801)) {
            assertEquals("VALIDATION_FAILED", error(400, call("POST", rotate, json("gracePeriodSeconds", grace), admin))
                    .getString("errorCode"));
        }
        assertStatus(404, call("POST", rotate, json("gracePeriodSeconds", 604800), admin));
        assertStatus(404, call("POST", rotate, new JsonObject(), admin));

        String update = GW + "/keys/99999999";
        var updateBody = keyUpdate(keyBody("PERSONAL", "1", "1", "contract"));
        for (Object invalid : List.of(0, 10001, 1.5, "2")) {
            assertEquals("VALIDATION_FAILED", error(400, call("PUT", update, updateBody.copy().put("maxConcurrentRequests", invalid), admin))
                    .getString("errorCode"));
        }
        assertStatus(404, call("PUT", update, updateBody.putNull("maxConcurrentRequests"), admin));
    }

    @Test void extensionSwitchAndRbac() throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        var disabled = await(Main.start(env.config(port, false, Map.of("APP_LEDGER_EXTENSION_ENABLED", "true"))));
        try {
            for (var operation : operations.values()) {
                String path = operation.path().replaceAll("\\{[^}]+}", "1");
                assertEquals(404, call(port, operation.method().name(), path, null, admin).statusCode(), operation.id());
            }
        } finally {
            await(disabled.close());
        }

        var missing = assertThrows(ExecutionException.class, () -> await(Main.start(env.config(port, false, GATEWAY_CONFIG))));
        assertInstanceOf(IllegalStateException.class, missing.getCause());
        assertTrue(missing.getCause().getMessage().contains("requires LedgerFacade. Enable APP_LEDGER_EXTENSION_ENABLED=true"));

        user("gw-no-permission", null);
        String token = login("gw-no-permission", password);
        for (var operation : operations.values()) {
            String path = operation.path().replaceAll("\\{[^}]+}", "1");
            assertEquals("FORBIDDEN", error(403, call(operation.method().name(), path, null, token)).getString("errorCode"),
                    operation.id());
        }
    }

    @Test void providerEncryptionAndReferenceProtection() throws Exception {
        var body = provider("protected", "OPENAI", "http://127.0.0.1:1");
        long before = epoch();
        var created = ok("gwCreateProvider", "/providers", body);
        String id = created.getString("id");
        String path = "/providers/" + id;
        assertEquals(before + 1, epoch());
        Row encrypted = providerSecret(id);
        String ciphertext = encrypted.getString("api_key_ciphertext");
        String iv = encrypted.getString("api_key_iv");
        var decoder = Base64.getDecoder();
        assertEquals(12, decoder.decode(iv).length);
        assertEquals(1, encrypted.getInteger("api_key_key_version"));
        var key = TestEnvironment.env("GW_MASTER_KEY", MASTER_KEY);
        if (key.isBlank()) key = MASTER_KEY;
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(decoder.decode(key), "AES"),
                new GCMParameterSpec(128, decoder.decode(iv)));
        assertEquals(CREDENTIAL, new String(cipher.doFinal(decoder.decode(ciphertext)), StandardCharsets.UTF_8));

        var update = body.copy().put("name", "protected-renamed");
        update.remove("apiKey");
        before = epoch();
        assertEquals("protected-renamed", ok("gwUpdateProvider", path, update).getString("name"));
        assertEquals(before + 1, epoch());
        assertEquals(encrypted.toJson(), providerSecret(id).toJson());

        var detail = ok("gwGetProvider", path, null);
        var list = item(ok("gwListProviders", "/providers?keyword=protected-renamed", null), "id", id);
        for (var response : List.of(created, detail, list)) {
            assertTrue(response.getBoolean("hasApiKey"));
            assertEquals("********", response.getString("apiKeyMasked"));
            assertFalse(response.containsKey("apiKey"));
            assertFalse(response.encode().contains(CREDENTIAL));
            assertFalse(response.encode().contains(ciphertext));
        }

        String route = ok("gwCreateRoute", "/routes", route("protected-reference", "CHAT", target(id, "model")))
                .getString("id");
        before = epoch();
        error(409, call("DELETE", GW + path, null, admin));
        assertEquals(before, epoch());
        ok("gwDeleteRoute", "/routes/" + route, null);
        before = epoch();
        ok("gwDeleteProvider", path, null);
        assertEquals(before + 1, epoch());
        error(404, call("GET", GW + path, null, admin));
    }

    @Test void providerKeyPoolCRUDAndDiagnostics() throws Exception {
        var probeCredential = new LinkedBlockingQueue<String>();
        var upstream = await(env.vertx.createHttpServer().requestHandler(request -> {
            probeCredential.add(request.getHeader("Authorization"));
            request.response().end("{}");
        }).listen(0, "127.0.0.1"));
        try {
            var body = provider("key-pool", "OPENAI", "http://127.0.0.1:" + upstream.actualPort())
                    .put("supportsResponsesApi", false);
            var created = ok("gwCreateProvider", "/providers", body);
            String path = "/providers/" + created.getString("id");
            String pool = path + "/keys";
            assertFalse(created.getBoolean("supportsResponsesApi"));
            assertEquals(1, created.getInteger("keyCount"));
            assertEquals(1, created.getInteger("activeKeyCount"));
            var defaultKey = new JsonArray(success("listGwProviderKeys", pool, null, admin).body()).getJsonObject(0);
            assertEquals("Default", defaultKey.getString("label"));
            assertFalse(defaultKey.getBoolean("coolingDown"));
            assertNull(defaultKey.getInteger("lastErrorCode"));

            long epoch = epoch();
            var second = ok("createGwProviderKey", pool, json("label", "Secondary", "apiKey", "test-secondary"));
            String keyPath = pool + "/" + second.getString("id");
            assertEquals(epoch + 1, epoch());
            assertEquals(100, second.getInteger("weight"));
            assertEquals(10, second.getInteger("priority"));
            assertEquals("********", second.getString("apiKeyMasked"));
            var patch = json("label", "Renamed", "priority", 0, "weight", 7, "enabled", false);
            var updated = ok("updateGwProviderKey", keyPath, patch);
            assertEquals("Renamed", updated.getString("label"));
            var provider = ok("gwGetProvider", path, null);
            assertEquals(2, provider.getInteger("keyCount"));
            assertEquals(1, provider.getInteger("activeKeyCount"));
            var probe = ok("testGwProviderKey", keyPath + "/test", null);
            assertTrue(probe.getBoolean("ok"));
            assertTrue(probe.getLong("latencyMs") >= 0);
            assertEquals("Bearer test-secondary", probeCredential.poll(2, TimeUnit.SECONDS));
            ok("resetGwProviderKeyCooldown", keyPath + "/reset-cooldown", null);

            body.put("apiKey", "rotated-default").put("supportsResponsesApi", true);
            assertTrue(ok("gwUpdateProvider", path, body).getBoolean("supportsResponsesApi"));
            ok("testGwProviderKey", pool + "/" + defaultKey.getString("id") + "/test", null);
            assertEquals("Bearer rotated-default", probeCredential.poll(2, TimeUnit.SECONDS));
            ok("deleteGwProviderKey", keyPath, null);
            error(404, call("POST", GW + keyPath + "/test", null, admin));
            error(409, call("DELETE", GW + pool + "/" + defaultKey.getString("id"), null, admin));
            ok("gwDeleteProvider", path, null);
        } finally {
            await(upstream.close());
        }
    }

    @Test void routeTierAndModelMetadataRoundTripAndAudioModesValidate() throws Exception {
        String providerId = addProvider("OPENAI");
        var tier = json("longContextThresholdTokens", 4000, "inputPriceNanoUsd", "1000000",
                "outputPriceNanoUsd", "2000000", "reasoningPriceNanoUsd", null,
                "cacheReadPriceNanoUsd", "3000000", "cacheWritePriceNanoUsd", "4000000");
        var targetTier = tier.copy().put("longContextThresholdTokens", 2000);
        var target = target(providerId, "test").put("upstreamPricingOverride", json("tieredPricing", targetTier));
        var body = route("tiered-meta", "CHAT", target)
                .put("tieredPricing", tier).put("routingStrategy", "CACHE_AFFINITY").put("stickyTtlSec", 300)
                .put("description", "模型简介").put("capabilities", json("vision", true))
                .put("contextWindow", 8192).put("maxOutputTokens", 1024).put("catalogVisible", false);
        var created = ok("gwCreateRoute", "/routes", body);
        var saved = ok("gwGetRoute", "/routes/" + created.getString("id"), null);
        assertEquals(targetTier, saved.getJsonArray("targets").getJsonObject(0)
                .getJsonObject("upstreamPricingOverride").getJsonObject("tieredPricing"));
        for (String field : List.of("tieredPricing", "routingStrategy", "stickyTtlSec", "description",
                "capabilities", "contextWindow", "maxOutputTokens", "catalogVisible")) {
            assertEquals(body.getValue(field), saved.getValue(field), field);
        }
        String path = "/routes/" + created.getString("id");
        for (var invalid : List.of(targetTier.copy().put("longContextThresholdTokens", 0),
                targetTier.copy().put("inputPriceNanoUsd", "-1"),
                targetTier.copy().put("inputPriceNanoUsd", "9223372036854775808"))) {
            target.getJsonObject("upstreamPricingOverride").put("tieredPricing", invalid);
            error(400, call("PUT", GW + path, body, admin));
        }
        var changedTier = targetTier.copy().put("inputPriceNanoUsd", "0");
        target.getJsonObject("upstreamPricingOverride").put("tieredPricing", changedTier);
        var updated = ok("gwUpdateRoute", path, body);
        assertEquals(changedTier, updated.getJsonArray("targets").getJsonObject(0)
                .getJsonObject("upstreamPricingOverride").getJsonObject("tieredPricing"));
        target.getJsonObject("upstreamPricingOverride").putNull("tieredPricing");
        var disabled = ok("gwUpdateRoute", path, body.putNull("tieredPricing"));
        assertNull(disabled.getValue("tieredPricing"));
        assertNull(disabled.getJsonArray("targets").getJsonObject(0).getValue("upstreamPricingOverride"));
        for (String[] audio : List.of(new String[]{"AUDIO_STT", "PER_AUDIO_SECOND"}, new String[]{"AUDIO_TTS", "PER_1K_CHARS"})) {
            var request = json("modelCode", audio[0].toLowerCase(java.util.Locale.ROOT), "displayName", audio[0],
                    "routeType", audio[0], "pricingMode", audio[1], "defaultMaxTokens", null, "enabled", true,
                    "targets", new JsonArray().add(target(providerId, "test")),
                    "pricingConfigJson", json("unitPriceNanoUsd", "500", "specMultipliers", new JsonArray()));
            var result = ok("gwCreateRoute", "/routes", request);
            assertEquals(audio[0], result.getString("routeType"));
            assertEquals(audio[1], result.getString("pricingMode"));
        }
    }

    @Test void providerProbeUsesProtocolHeadersAndRedactsUpstreamErrors() throws Exception {
        var requests = new LinkedBlockingQueue<JsonObject>();
        var upstream = await(env.vertx.createHttpServer().requestHandler(request -> {
            requests.add(json("uri", request.uri(), "authorization", request.getHeader("Authorization"),
                    "apiKey", request.getHeader("x-api-key"), "version", request.getHeader("anthropic-version"),
                    "googleKey", request.getHeader("x-goog-api-key"), "keyQuery", request.getParam("key")));
            boolean gemini = request.path().equals("/v1beta/models");
            request.response().setStatusCode(gemini ? 401 : 200)
                    .end(gemini ? "private upstream error " + CREDENTIAL : "{}");
        }).listen(0, "127.0.0.1"));
        try {
            for (String protocol : List.of("OPENAI", "ANTHROPIC", "GEMINI")) {
                String providerId = ok("gwCreateProvider", "/providers",
                        provider("probe-" + protocol, protocol, "http://127.0.0.1:" + upstream.actualPort())).getString("id");
                var result = ok("gwTestProvider", "/providers/" + providerId + "/test", null);
                assertEquals(!protocol.equals("GEMINI"), result.getBoolean("ok"));
                assertEquals(protocol.equals("GEMINI") ? 401 : 200, result.getInteger("httpStatus"));
                assertTrue(result.getLong("latencyMs") >= 0);
                assertFalse(result.encode().contains(CREDENTIAL));
                assertFalse(result.encode().contains("private upstream error"));
                var request = requests.poll(2, TimeUnit.SECONDS);
                assertNotNull(request);
                switch (protocol) {
                    case "OPENAI" -> {
                        assertEquals("/v1/models", request.getString("uri"));
                        assertEquals("Bearer " + CREDENTIAL, request.getString("authorization"));
                    }
                    case "ANTHROPIC" -> {
                        assertEquals("/v1/models", request.getString("uri"));
                        assertEquals(CREDENTIAL, request.getString("apiKey"));
                        assertEquals("2023-06-01", request.getString("version"));
                    }
                    case "GEMINI" -> {
                        assertEquals("/v1beta/models", request.getString("uri"));
                        assertEquals(CREDENTIAL, request.getString("googleKey"));
                        assertNull(request.getValue("keyQuery"));
                    }
                    default -> fail(protocol);
                }
                ok("gwDeleteProvider", "/providers/" + providerId, null);
            }
        } finally {
            await(upstream.close());
        }
    }

    @Test void discoverProviderModelsCoversAllProtocolsAndKeySelection() throws Exception {
        var requests = new LinkedBlockingQueue<JsonObject>();
        var upstream = await(env.vertx.createHttpServer().requestHandler(request -> {
            requests.add(json("uri", request.uri(), "authorization", request.getHeader("Authorization"),
                    "apiKey", request.getHeader("x-api-key"), "version", request.getHeader("anthropic-version"),
                    "googleKey", request.getHeader("x-goog-api-key"), "keyQuery", request.getParam("key")));
            if (request.path().equals("/v1beta/models")) {
                request.response().putHeader("Content-Type", "application/json").end(new JsonObject().put("models", new JsonArray()
                        .add(new JsonObject().put("name", "models/gemini-2.5-flash").put("displayName", "Gemini 2.5 Flash")
                                .put("description", "Fast multimodal").put("inputTokenLimit", 1048576).put("outputTokenLimit", 65536))
                        .add(new JsonObject().put("name", "models/text-embedding-004").put("displayName", "Embedding 004"))
                        .add(new JsonObject().put("name", "models/imagen-3.0-generate").put("displayName", "Imagen 3"))
                        .add(new JsonObject().put("name", "models/veo-2.0-generate").put("displayName", "Veo 2"))).encode());
            } else if ("key-anthropic".equals(request.getHeader("x-api-key")) || "secondary-key".equals(request.getHeader("x-api-key"))) {
                request.response().putHeader("Content-Type", "application/json").end(new JsonObject().put("data", new JsonArray()
                        .add(new JsonObject().put("id", "claude-3-7-sonnet-20250219").put("display_name", "Claude 3.7 Sonnet"))).encode());
            } else {
                request.response().putHeader("Content-Type", "application/json").end(new JsonObject().put("data", new JsonArray()
                        .add(new JsonObject().put("id", "gpt-4o"))
                        .add(new JsonObject().put("id", "whisper-1"))
                        .add(new JsonObject().put("id", "gpt-4o-mini-tts"))
                        .add(new JsonObject().put("id", "text-embedding-3-large"))
                        .add(new JsonObject().put("id", "dall-e-3"))
                        .add(new JsonObject().put("id", "sora-1"))).encode());
            }
        }).listen(0, "127.0.0.1"));
        try {
            String baseUrl = "http://127.0.0.1:" + upstream.actualPort();
            String openaiId = ok("gwCreateProvider", "/providers",
                    provider("disc-openai", "OPENAI", baseUrl).put("apiKey", "key-openai")).getString("id");
            var openaiModels = new JsonArray(success("discoverGwProviderModels",
                    "/providers/" + openaiId + "/discover-models", null, admin).body());
            assertEquals("CHAT", item(openaiModels, "upstreamModel", "gpt-4o").getString("routeType"));
            assertEquals("AUDIO_STT", item(openaiModels, "upstreamModel", "whisper-1").getString("routeType"));
            assertEquals("AUDIO_TTS", item(openaiModels, "upstreamModel", "gpt-4o-mini-tts").getString("routeType"));
            assertEquals("EMBEDDING", item(openaiModels, "upstreamModel", "text-embedding-3-large").getString("routeType"));
            assertEquals("IMAGE", item(openaiModels, "upstreamModel", "dall-e-3").getString("routeType"));
            assertEquals("VIDEO", item(openaiModels, "upstreamModel", "sora-1").getString("routeType"));
            var oaReq = requests.poll(2, TimeUnit.SECONDS);
            assertNotNull(oaReq);
            assertEquals("/v1/models", oaReq.getString("uri"));
            assertEquals("Bearer key-openai", oaReq.getString("authorization"));

            String anthropicId = ok("gwCreateProvider", "/providers",
                    provider("disc-anthropic", "ANTHROPIC", baseUrl).put("apiKey", "key-anthropic")).getString("id");
            var secondaryKey = ok("createGwProviderKey", "/providers/" + anthropicId + "/keys",
                    json("label", "Secondary", "apiKey", "secondary-key", "priority", 20, "weight", 100, "enabled", true));
            var anthropicModels = new JsonArray(success("discoverGwProviderModels",
                    "/providers/" + anthropicId + "/discover-models?providerKeyId=" + secondaryKey.getString("id"),
                    null, admin).body());
            assertEquals("Claude 3.7 Sonnet", item(anthropicModels, "upstreamModel", "claude-3-7-sonnet-20250219").getString("displayName"));
            var anReq = requests.poll(2, TimeUnit.SECONDS);
            assertNotNull(anReq);
            assertEquals("secondary-key", anReq.getString("apiKey"));
            assertEquals("2023-06-01", anReq.getString("version"));

            String geminiId = ok("gwCreateProvider", "/providers",
                    provider("disc-gemini", "GEMINI", baseUrl).put("apiKey", "key-gemini")).getString("id");
            var geminiModels = new JsonArray(success("discoverGwProviderModels",
                    "/providers/" + geminiId + "/discover-models", null, admin).body());
            var flash = item(geminiModels, "upstreamModel", "gemini-2.5-flash");
            assertEquals("CHAT", flash.getString("routeType"));
            assertEquals("Gemini 2.5 Flash", flash.getString("displayName"));
            assertEquals(1048576, flash.getInteger("contextWindow"));
            assertEquals(65536, flash.getInteger("maxOutputTokens"));
            assertEquals("EMBEDDING", item(geminiModels, "upstreamModel", "text-embedding-004").getString("routeType"));
            assertEquals("IMAGE", item(geminiModels, "upstreamModel", "imagen-3.0-generate").getString("routeType"));
            assertEquals("VIDEO", item(geminiModels, "upstreamModel", "veo-2.0-generate").getString("routeType"));
            var gmReq = requests.poll(2, TimeUnit.SECONDS);
            assertNotNull(gmReq);
            assertEquals("/v1beta/models", gmReq.getString("uri"));
            assertEquals("key-gemini", gmReq.getString("googleKey"));
            assertNull(gmReq.getValue("keyQuery"));

            ok("gwDeleteProvider", "/providers/" + openaiId, null);
            ok("gwDeleteProvider", "/providers/" + anthropicId, null);
            ok("gwDeleteProvider", "/providers/" + geminiId, null);
        } finally {
            await(upstream.close());
        }
    }

    @Test void mixedChatRouteAndV007Boundaries() throws Exception {
        String openai = addProvider("OPENAI");
        String anthropic = addProvider("ANTHROPIC");
        String gemini = addProvider("GEMINI");
        String longest = "模".repeat(256);
        String modelCode = "m".repeat(128);
        var mixed = route(modelCode, "CHAT", target(openai, longest), target(anthropic, "claude"), target(gemini, "gemini"))
                .put("displayName", "路".repeat(128));
        var created = ok("gwCreateRoute", "/routes", mixed);
        String id = created.getString("id");
        String path = "/routes/" + id;
        error(409, call("POST", GW + "/routes", mixed, admin));
        var detail = ok("gwGetRoute", path, null);
        assertEquals(mixed.getString("displayName"), detail.getString("displayName"));
        assertEquals(modelCode, detail.getString("modelCode"));
        assertTrue(detail.containsKey("defaultMaxTokens"));
        assertNull(detail.getValue("defaultMaxTokens"));
        var targets = detail.getJsonArray("targets");
        assertEquals(Set.of("OPENAI", "ANTHROPIC", "GEMINI"), values(targets, "providerProtocol"));
        assertEquals(longest, item(targets, "providerId", openai).getString("upstreamModel"));
        assertEquals("256", sqlValue("SELECT CHAR_LENGTH(upstream_model) FROM gw_route_target WHERE route_id=? AND provider_id=?", id, openai));
        assertNull(row("SELECT default_max_tokens FROM gw_model_route WHERE id=?", id).getValue(0));
        assertEquals(id, item(ok("gwListRoutes", "/routes?routeType=CHAT&keyword=" + modelCode, null), "id", id).getString("id"));
        assertEquals(Integer.MAX_VALUE,
                ok("gwUpdateRoute", path, mixed.copy().put("defaultMaxTokens", Integer.MAX_VALUE)).getInteger("defaultMaxTokens"));
        assertEquals(Integer.MAX_VALUE, ok("gwGetRoute", path, null).getInteger("defaultMaxTokens"));

        var tooLong = route("too-long", "CHAT", target(openai, longest + "模"));
        error(400, call("POST", GW + "/routes", tooLong, admin));
        for (String type : List.of("EMBEDDING", "IMAGE", "VIDEO")) {
            var restricted = route("restricted-" + type, type, target(openai, "allowed"), target(anthropic, "unsupported"));
            var failure = error(422, call("POST", GW + "/routes", restricted, admin));
            assertEquals("VALIDATION_FAILED", failure.getString("errorCode"));
            assertEquals(new JsonArray().add(json("field", "targets/1/providerId", "message", "ANTHROPIC targets only support CHAT")),
                    failure.getJsonArray("fieldErrors"));

            var valid = route("valid-" + type, type, target(openai, "model"), target(gemini, "model"));
            var route = ok("gwCreateRoute", "/routes", valid);
            String otherPath = "/routes/" + route.getString("id");
            assertNull(ok("gwGetRoute", otherPath, null).getValue("defaultMaxTokens"));
            ok("gwDeleteRoute", otherPath, null);
        }
        ok("gwDeleteRoute", path, null);
    }

    @Test void virtualKeyLimitsSecretsAndDataScopes() throws Exception {
        String ownDept = department("Key scope department", null);
        String child = department("Key scope child", ownDept);
        String customDept = department("Assigned custom department", null);
        String customChild = department("Assigned custom child", customDept);
        String selfId = user("gw-self", ownDept);
        String deptId = user("gw-dept", ownDept);
        String customId = user("gw-custom", ownDept);
        String childOwner = user("gw-child-owner", child);
        String replacement = user("gw-child-replacement", child);
        String assignedOwner = user("gw-assigned-owner", customDept);
        String customChildOwner = user("gw-assigned-child-owner", customChild);
        role(selfId, "SELF", null);
        role(deptId, "DEPT", null);
        role(customId, "CUSTOM", customDept);
        String self = login("gw-self", password);
        String dept = login("gw-dept", password);
        String custom = login("gw-custom", password);

        var personal = keyBody("PERSONAL", selfId, ownDept, "scope-self");
        var managed = keyBody("PERSONAL", deptId, ownDept, "scope-managed");
        var unlimited = managed.copy();
        LIMIT_FIELDS.forEach(field -> unlimited.putNull(field));
        var issued = issue("gwCreateKey", "/keys", unlimited, admin);
        String id = issued.getString("id");
        String path = "/keys/" + id;
        assertLimits(id, ok("gwGetKey", path, null), false);

        var zero = keyUpdate(managed);
        assertLimits(id, ok("gwUpdateKey", path, zero), true);
        assertLimits(id, ok("gwGetKey", path, null), true);
        String storage = sqlValue("SELECT key_hash FROM gw_virtual_key WHERE id=?", id);
        assertEquals(sha256(issued.getString("plaintextKey")), storage);
        var rotated = issue("gwRotateKey", path + "/rotate", null, admin);
        String rotatedSecret = rotated.getString("plaintextKey");
        assertNotEquals(issued.getString("plaintextKey"), rotatedSecret);
        assertNotEquals(storage, sha256(rotatedSecret));
        assertEquals(sha256(rotatedSecret), sqlValue("SELECT key_hash FROM gw_virtual_key WHERE id=?", id));

        String usagePrefix = env.prefix + "gw:spend:key:" + id + ":";
        String month = java.time.YearMonth.now(java.time.ZoneOffset.UTC).format(java.time.format.DateTimeFormatter.ofPattern("uuuuMM"));
        await(env.redis.send(Request.cmd(Command.MSET).arg(usagePrefix + month).arg("12").arg(usagePrefix + "total").arg("23")));
        for (var view : List.of(ok("gwGetKey", path, null), item(ok("gwListKeys", "/keys?keyword=scope-managed", null), "id", id))) {
            assertTrue(view.containsKey("keyPrefix"));
            assertEquals(rotated.getString("keyPrefix"), view.getString("keyPrefix"));
            assertFalse(view.containsKey("plaintextKey"));
            assertFalse(view.encode().contains(rotatedSecret));
            assertFalse(view.encode().contains(issued.getString("plaintextKey")));
            assertEquals("12", view.getString("currentMonthUsedNanoUsd"));
            assertEquals("23", view.getString("totalUsedNanoUsd"));
        }

        fieldError("rpmLimit", "A value at or below the self-service maximum is required",
                call("POST", GW + "/keys", personal.copy().put("rpmLimit", 31), self));
        issue("gwCreateKey", "/keys", personal.copy().put("name", "fallback-self").put("rpmLimit", 30), self);
        ok("gwUpdateDeptBudget", "/budgets/dept/" + ownDept, budget("0", 5));
        fieldError("rpmLimit", "A value at or below the self-service maximum is required",
                call("POST", GW + "/keys", personal.copy().put("rpmLimit", 6), self));
        for (String field : LIMIT_FIELDS.subList(0, 4)) {
            fieldError(field, "A value at or below the self-service maximum is required",
                    call("POST", GW + "/keys", personal.copy().putNull(field), self));
        }
        var selfKey = issue("gwCreateKey", "/keys", personal.copy().put("rpmLimit", 5), self);
        String selfPath = "/keys/" + selfKey.getString("id");
        assertEquals(selfId, ok("gwGetKey", selfPath, null, self).getString("ownerUserId"));
        assertEquals(Set.of(selfId), values(ok("gwListKeys", "/keys", null, self).getJsonArray("items"), "ownerUserId"));
        fieldError("rpmLimit", "A value at or below the self-service maximum is required",
                call("PUT", GW + selfPath, zero.copy().putNull("rpmLimit"), self));
        error(404, call("GET", GW + path, null, self));
        error(404, call("PUT", GW + path, zero, self));
        error(404, call("POST", GW + path + "/revoke-secondary", null, self));
        assertFalse(ok(REVOKE_SECONDARY, selfPath + "/revoke-secondary", null, self).getBoolean("secondaryKeyActive"));
        error(403, call("POST", GW + "/keys", personal.copy().put("keyType", "SERVICE"), self));
        error(403, call("POST", GW + selfPath + "/transfer", json("ownerUserId", deptId), self));

        String service = issue("gwCreateKey", "/keys", keyBody("SERVICE", childOwner, child, "dept-service"), dept).getString("id");
        String servicePath = "/keys/" + service;
        assertEquals(replacement, ok("gwTransferKey", servicePath + "/transfer", json("ownerUserId", replacement), dept)
                .getString("ownerUserId"));
        error(409, call("POST", GW + path + "/transfer", json("ownerUserId", selfId), dept));
        assertEquals(Set.of(ownDept, child), values(ok("gwListKeys", "/keys", null, dept).getJsonArray("items"), "deptId"));
        assertEquals(deptId, ok("gwGetKey", path, null, dept).getString("ownerUserId"));
        assertEquals("dept-edited", ok("gwUpdateKey", servicePath, zero.copy().put("name", "dept-edited"), dept).getString("name"));

        var assigned = issue("gwCreateKey", "/keys", keyBody("SERVICE", assignedOwner, customDept, "custom-parent"), custom);
        var descendant = issue("gwCreateKey", "/keys", keyBody("PERSONAL", customChildOwner, customChild, "custom-child"), custom);
        String assignedPath = "/keys/" + assigned.getString("id");
        String descendantPath = "/keys/" + descendant.getString("id");
        assertEquals(assignedOwner, ok("gwGetKey", assignedPath, null, custom).getString("ownerUserId"));
        assertEquals("custom-edited", ok("gwUpdateKey", descendantPath, zero.copy().put("name", "custom-edited"), custom).getString("name"));
        assertEquals(Set.of(customDept, customChild), values(ok("gwListKeys", "/keys", null, custom).getJsonArray("items"), "deptId"));
        error(404, call("GET", GW + descendantPath, null, dept));
        error(404, call("PUT", GW + descendantPath, zero, dept));
        error(404, call("GET", GW + servicePath, null, custom));
        error(404, call("PUT", GW + servicePath, zero, custom));
        error(403, call("POST", GW + "/keys", keyBody("PERSONAL", selfId, ownDept, "forbidden-custom"), custom));
        assertEquals(customChild, ok("gwGetKey", descendantPath, null).getString("deptId"));

        error(409, call("DELETE", GW + path, null, admin));
        assertEquals("REVOKED", ok("gwRevokeKey", path + "/revoke", null).getString("status"));
        ok("gwDeleteKey", path, null);
        error(404, call("GET", GW + path, null, admin));
    }

    @Test void platformLifecycleEventsChangeOnlyPersonalKeys() throws Exception {
        String initial = department("Lifecycle source", null);
        String destination = department("Lifecycle destination", null);
        for (String kind : List.of(UserLifecycle.USER_DISABLED, UserLifecycle.USER_DELETED, UserLifecycle.USER_DEPT_CHANGED)) {
            String owner = user("gw-" + kind.toLowerCase(java.util.Locale.ROOT), initial);
            String personal = issue("gwCreateKey", "/keys", keyBody("PERSONAL", owner, initial, kind + "-personal"), admin).getString("id");
            String service = issue("gwCreateKey", "/keys", keyBody("SERVICE", owner, initial, kind + "-service"), admin).getString("id");
            String userPath = API + "/users/" + owner;
            long before = epoch();
            boolean moving = kind.equals(UserLifecycle.USER_DEPT_CHANGED);
            if (moving) {
                assertStatus(200, call("PATCH", userPath, json("deptId", initial, "nickname", "Same department"), admin));
                assertNull(lifecycleEvents.poll(500, TimeUnit.MILLISECONDS), "Unchanged department published a lifecycle event");
                assertEquals(before, epoch());
                assertStatus(200, call("PATCH", userPath, json("deptId", destination), admin));
            } else if (kind.equals(UserLifecycle.USER_DISABLED)) {
                assertStatus(200, call("PUT", userPath + "/status", json("enabled", false), admin));
            } else {
                assertStatus(204, call("DELETE", userPath, null, admin));
            }
            var event = lifecycleEvents.poll(3, TimeUnit.SECONDS);
            assertNotNull(event, kind);
            assertEquals(kind, event.getString("eventType"));
            assertEquals(owner, event.getString("userId"));
            assertEquals(initial, event.getString("oldDeptId"));
            if (moving) assertEquals(destination, event.getString("newDeptId"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (epoch() == before && System.nanoTime() < deadline) Thread.sleep(25);
            assertEquals(before + 1, epoch());

            var personalView = ok("gwGetKey", "/keys/" + personal, null);
            assertEquals(moving ? "ACTIVE" : "REVOKED", personalView.getString("status"));
            assertEquals(moving ? destination : initial, personalView.getString("deptId"));
            var serviceView = ok("gwGetKey", "/keys/" + service, null);
            assertEquals("ACTIVE", serviceView.getString("status"));
            assertEquals(initial, serviceView.getString("deptId"));
            assertEquals(owner, serviceView.getString("ownerUserId"));
        }
    }

    @Test void budgetTemplatesGrantsTopUpsAndLedgerReconciliation() throws Exception {
        String dept = department("Budget department", null);
        String owner = user("gw-budget-owner", dept);
        role(owner, "SELF", null);
        String self = login("gw-budget-owner", password);
        var fallback = ok("gwGetSelfKeyTemplate", "/budgets/self-template", null, self);
        assertEquals(dept, fallback.getString("deptId"));
        assertEquals("20000000000", fallback.getString("selfKeyMaxMonthlyQuotaNanoUsd"));
        assertEquals(30, fallback.getInteger("selfKeyMaxRpm"));

        String path = "/budgets/dept/" + dept;
        var policy = budget(BASE_BUDGET, 7);
        var first = ok("gwUpdateDeptBudget", path, policy);
        String account = first.getString("ledgerAccountId");
        assertEquals(BASE_BUDGET, first.getString("budgetLimitNanoUsd"));
        assertEquals(first, ok("gwUpdateDeptBudget", path, policy));
        assertEquals("1", sqlValue("SELECT COUNT(*) FROM ledger_tx WHERE ledger_code=? AND tx_type='GRANT'", LEDGER));

        var local = ok("gwGetSelfKeyTemplate", "/budgets/self-template", null, self);
        assertEquals("100", local.getString("selfKeyMaxMonthlyQuotaNanoUsd"));
        assertEquals(7, local.getInteger("selfKeyMaxRpm"));

        var topUp = json("amountNanoUsd", "77", "idempotencyKey", "gw-budget-topup", "remark", "additional allocation");
        var posted = ok("gwTopUpDeptBudget", path + "/top-up", topUp);
        assertEquals(posted, ok("gwTopUpDeptBudget", path + "/top-up", topUp));
        assertEquals("LEDGER_IDEMPOTENCY_CONFLICT",
                error(409, call("POST", GW + path + "/top-up", topUp.copy().put("amountNanoUsd", "78"), admin)).getString("errorCode"));
        assertEquals("2", sqlValue("SELECT COUNT(*) FROM ledger_tx WHERE ledger_code=? AND tx_type='GRANT'", LEDGER));

        long accountId = Long.parseLong(account);
        var accountRow = await(ledger.accounts().getAccount(LEDGER, accountId));
        assertEquals("DEPT:" + dept + ":BUDGET:" + first.getString("budgetMonth").replace("-", ""), accountRow.accountCode());
        long revenue = row("SELECT id FROM ledger_account WHERE ledger_code=? AND account_code='SYS:INTERNAL_REVENUE'", LEDGER).getLong(0);
        await(ledger.posting().postTransaction(new PostTxCommand(LEDGER, "test-consume",
                TxType.CONSUME, List.of(
                new EntryCommand(accountId, "USD_NANO", Direction.DEBIT, 11),
                new EntryCommand(revenue, "USD_NANO", Direction.CREDIT, 11)),
                null, null, null, null, null)));
        await(ledger.holds().createHold(new CreateHoldCommand(LEDGER, "test-hold", accountId, "USD_NANO", 5,
                Instant.now().plusSeconds(300), null, null, null, null)));
        var snapshot = item(ok("gwListBudgets", "/budgets?deptId=" + dept, null), "deptId", dept);
        assertEquals(account, snapshot.getString("ledgerAccountId"));
        assertEquals(first.getString("budgetMonth"), snapshot.getString("budgetMonth"));
        assertEquals("9007199254740993200", snapshot.getString("budgetLimitNanoUsd"));
        assertEquals("11", snapshot.getString("spentNanoUsd"));
        assertEquals("5", snapshot.getString("frozenNanoUsd"));
        assertEquals("9007199254740993184", snapshot.getString("availableNanoUsd"));
        assertTrue(await(ledger.reconciliation().reconcile(LEDGER)).balanced());
    }

    private HttpResponse<String> success(String operationId, String path, JsonObject body, String token) throws Exception {
        var operation = operations.get(operationId);
        var response = call(operation.method().name(), GW + path, body, token);
        assertStatus(operation.success(), response);
        assertTrue((GW + path.split("\\?", 2)[0]).matches(operation.path().replaceAll("\\{[^}]+}", "[^/]+")), operationId);
        if (operation.success() != 204) contract.validateResponse(operation, Json.decodeValue(response.body()));
        covered.add(operationId);
        return response;
    }

    private JsonObject ok(String operation, String path, JsonObject body) throws Exception {
        return ok(operation, path, body, admin);
    }

    private JsonObject ok(String operation, String path, JsonObject body, String token) throws Exception {
        var response = success(operation, path, body, token);
        return response.statusCode() == 204 ? null : new JsonObject(response.body());
    }

    private JsonObject issue(String operation, String path, JsonObject body, String token) throws Exception {
        var response = success(operation, path, body, token);
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        var key = new JsonObject(response.body());
        assertFalse(key.getString("plaintextKey").isBlank());
        assertFalse(key.getString("keyPrefix").isBlank());
        return key;
    }

    private String login(String username, String password) throws Exception {
        var response = call("POST", API + "/auth/login", json("username", username, "password", password), null);
        assertStatus(201, response);
        return new JsonObject(response.body()).getString("accessToken");
    }

    private HttpResponse<String> call(String method, String path, JsonObject body, String token) throws Exception {
        return call(env.port, method, path, body, token);
    }

    private HttpResponse<String> call(int port, String method, String path, JsonObject body, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(25));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        return http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body.encode())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertStatus(int status, HttpResponse<String> response) {
        assertEquals(status, response.statusCode(), () -> response.request().method() + " " + response.uri() + " " + response.body());
    }

    private static JsonObject error(int status, HttpResponse<String> response) {
        assertStatus(status, response);
        var result = new JsonObject(response.body());
        assertEquals(status, result.getInteger("status"));
        return result;
    }

    private static void fieldError(String field, String message, HttpResponse<String> response) {
        var result = error(422, response);
        assertEquals("VALIDATION_FAILED", result.getString("errorCode"));
        assertEquals(new JsonArray().add(json("field", field, "message", message)), result.getJsonArray("fieldErrors"));
    }

    private long epoch() throws Exception {
        var result = await(env.redis.send(Request.cmd(Command.GET).arg(env.prefix + "gw:epoch")));
        return result == null ? 0 : result.toLong();
    }

    private String department(String name, String parent) throws Exception {
        return insert("INSERT INTO sys_dept (name,parent_id) VALUES (?,?)", name, parent);
    }

    private String user(String username, String dept) throws Exception {
        return insert("INSERT INTO sys_user (username,nickname,dept_id,password_hash) VALUES (?,?,?,?)",
                username, username, dept, BCrypt.hashpw(password, BCrypt.gensalt(4)));
    }

    private void role(String user, String scope, String customDept) throws Exception {
        String role = insert("INSERT INTO sys_role (code,name,data_scope) VALUES (?,?,?)", "GW_" + scope + "_" + user, scope, scope);
        execute("INSERT INTO sys_user_role (user_id,role_id) VALUES (?,?)", user, role);
        execute("""
                INSERT INTO sys_role_menu (role_id,menu_id)
                SELECT ?,id FROM sys_menu WHERE permission LIKE 'gw:key:%' OR permission='gw:budget:self-template'
                """, role);
        if (customDept != null) execute("INSERT INTO sys_role_dept (role_id,dept_id) VALUES (?,?)", role, customDept);
    }

    private void assertLimits(String id, JsonObject key, boolean zero) throws Exception {
        Row database = row("SELECT " + String.join(",", LIMIT_COLUMNS) + " FROM gw_virtual_key WHERE id=?", id);
        for (int index = 0; index < LIMIT_FIELDS.size(); index++) {
            String field = LIMIT_FIELDS.get(index);
            assertTrue(key.containsKey(field), field);
            Object expected = index < 3 ? (Object) 0 : "0";
            assertEquals(zero ? expected : null, key.getValue(field), field);
            assertEquals(zero ? "0" : null, java.util.Objects.toString(database.getValue(index), null), LIMIT_COLUMNS.get(index));
        }
    }

    private Row providerSecret(String id) throws Exception {
        return row("SELECT api_key_ciphertext,api_key_iv,api_key_key_version FROM gw_provider WHERE id=?", id);
    }

    private String addProvider(String protocol) throws Exception {
        return ok("gwCreateProvider", "/providers", provider("route-" + protocol, protocol, "http://127.0.0.1:1")).getString("id");
    }

    private String insert(String statement, Object... parameters) throws Exception {
        return Long.toString(await(env.setup.preparedQuery(statement).execute(Tuple.from(parameters))).property(MySQLClient.LAST_INSERTED_ID));
    }

    private void execute(String statement, Object... parameters) throws Exception {
        await(env.setup.preparedQuery(statement).execute(Tuple.from(parameters)));
    }

    private Row row(String statement, Object... parameters) throws Exception {
        return await(env.setup.preparedQuery(statement).execute(Tuple.from(parameters))).iterator().next();
    }

    private String sqlValue(String statement, Object... parameters) throws Exception {
        return row(statement, parameters).getValue(0).toString();
    }

    private static JsonObject provider(String name, String protocol, String url) {
        return json("name", name, "protocol", protocol, "baseUrl", url, "apiKey", CREDENTIAL, "injectStreamUsage", true,
                "chargeOnSafetyBlock", false, "timeoutMs", 2000, "defaultHeaders", new JsonObject(), "enabled", true);
    }

    private static JsonObject target(String provider, String model) {
        return json("providerId", provider, "upstreamModel", model, "weight", 100, "priority", 10, "enabled", true);
    }

    private static JsonObject route(String model, String type, JsonObject... targets) {
        var result = json("modelCode", model, "displayName", "Test " + type, "routeType", type,
                "defaultMaxTokens", null, "enabled", true, "targets", new JsonArray(List.of(targets)));
        if (Set.of("CHAT", "EMBEDDING").contains(type)) {
            result.put("pricingMode", "TOKEN");
            for (String dimension : List.of("input", "output", "reasoning", "cacheRead", "cacheWrite")) {
                result.put(dimension + "PriceNanoUsdPerMillionTokens", "0");
            }
        } else {
            result.put("pricingMode", "PER_JOB").put("pricingConfigJson", json("unitPriceNanoUsd", "1", "specMultipliers", new JsonArray()));
        }
        return result;
    }

    private static JsonObject keyBody(String type, String owner, String dept, String name) {
        return json("keyType", type, "ownerUserId", owner, "deptId", dept, "name", name,
                "allowedModels", new JsonArray(), "expiresAt", null, "rpmLimit", 0, "tpmLimit", 0,
                "maxConcurrentJobs", 0, "monthlyQuotaNanoUsd", "0", "totalQuotaNanoUsd", "0");
    }

    private static JsonObject keyUpdate(JsonObject create) {
        var update = create.copy();
        for (String field : List.of("keyType", "ownerUserId", "deptId")) update.remove(field);
        return update;
    }

    private static JsonObject budget(String amount, int rpm) {
        return json("monthlyBaseBudgetNanoUsd", amount, "warningThresholdPct", 80, "selfKeyMaxMonthlyQuotaNanoUsd", "100",
                "selfKeyMaxRpm", rpm, "selfKeyMaxTpm", 500, "selfKeyMaxConcurrentJobs", 1);
    }

    private static JsonObject item(JsonObject page, String field, String value) {
        return item(page.getJsonArray("items"), field, value);
    }

    private static JsonObject item(JsonArray items, String field, String value) {
        return items.stream().map(JsonObject.class::cast).filter(item -> value.equals(item.getString(field))).findFirst().orElseThrow();
    }

    private static Set<String> values(JsonArray items, String field) {
        return items.stream().map(JsonObject.class::cast).map(item -> item.getString(field)).collect(Collectors.toSet());
    }

    private static JsonObject json(Object... fields) {
        var object = new JsonObject();
        for (int index = 0; index < fields.length; index += 2) object.put((String) fields[index], fields[index + 1]);
        return object;
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
