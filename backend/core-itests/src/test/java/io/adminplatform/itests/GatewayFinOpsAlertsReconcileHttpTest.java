package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.gateway.GwEpochService;
import io.adminplatform.extension.gateway.GwLedgerBridge;
import io.adminplatform.extension.gateway.UsageRecordEvent;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.adminplatform.http.Contract;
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
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.mindrot.jbcrypt.BCrypt;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class GatewayFinOpsAlertsReconcileHttpTest {
    private static final String API = "/api/v1";
    private static final String GW = API + "/gw";
    private static final String MASTER_KEY = TestEnvironment.randomGatewayMasterKey();
    private static final String WEBHOOK_SECRET = "g73-hmac-secret-token";

    @TempDir static Path artifacts;
    private final Contract contract = new Contract();
    private final Map<String, Contract.Operation> ops = contract.operations().stream()
            .collect(Collectors.toMap(Contract.Operation::id, op -> op));
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final String password = UUID.randomUUID().toString();
    private final Map<String, CompletableFuture<JsonObject>> usageEvents = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<RecordedWebhook> recordedWebhooks = new CopyOnWriteArrayList<>();
    private final AtomicInteger redirectedTargetHits = new AtomicInteger();

    private TestEnvironment env;
    private HttpServer mockUpstream;
    private HttpServer mockWebhook;
    private Pool appPool;
    private EventBus bus;

    private String adminToken;
    private String deptA;
    private String deptB;
    private String deptMgrRoleId;
    private String deptMgrAToken;
    private String deptMgrAId;
    private String providerOkId;
    private String providerDownId;
    private String routeOkId;
    private String routeDownId;
    private String projAlphaCode;
    private String keyAlphaId;
    private String keyAlphaPlaintext;

    private record RecordedWebhook(String path, String eventHeader, String timestamp, String signature, String rawBody) {}

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        execute(env.setup, "UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");

        mockUpstream = await(env.vertx.createHttpServer().requestHandler(this::handleUpstream).listen(0, "127.0.0.1"));
        mockWebhook = await(env.vertx.createHttpServer().requestHandler(this::handleWebhook).listen(0, "127.0.0.1"));

        var fixture = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appPool = context.getService(Pool.class).orElseThrow();
                context.getService(LedgerFacade.class).orElseThrow();
                bus = context.getService(Vertx.class).orElseThrow().eventBus();
                bus.<JsonObject>consumer(UsageRecordEvent.ADDRESS, msg -> {
                    var fut = usageEvents.get(msg.body().getString("requestId"));
                    if (fut != null) fut.complete(msg.body());
                });
            }
        };

        var cfg = new HashMap<String, String>();
        cfg.put("APP_LEDGER_EXTENSION_ENABLED", "true");
        cfg.put("APP_AI_GATEWAY_EXTENSION_ENABLED", "true");
        cfg.put("APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER_KEY);
        cfg.put("APP_AI_GATEWAY_EXTENSION_SNAPSHOT_REFRESH_MS", "200");
        cfg.put("APP_AI_GATEWAY_EXTENSION_INGESTION_BATCH_SIZE", "1");
        cfg.put("APP_AI_GATEWAY_EXTENSION_INGESTION_FLUSH_INTERVAL_MS", "50");
        cfg.put("APP_AI_GATEWAY_EXTENSION_RECONCILE_INTERVAL_MS", "0");
        cfg.put("APP_AI_GATEWAY_EXTENSION_ALERT_EVAL_INTERVAL_MS", "0");
        cfg.put("APP_AI_GATEWAY_EXTENSION_WEBHOOK_ALLOW_PRIVATE", "true");
        cfg.put("APP_AI_GATEWAY_EXTENSION_WEBHOOK_TIMEOUT_MS", "3000");
        cfg.put("HTTP_TIMEOUT_MS", "20000");
        cfg.put("MYSQL_POOL_SIZE", "1");

        env.application = await(Main.start(env.config(env.port, false, cfg),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), fixture)));

        adminToken = login(env.port, "admin", env.seedPassword);
        deptA = insert(env.setup, "INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "Alert-DeptA", null);
        deptB = insert(env.setup, "INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "Alert-DeptB", null);

        deptMgrRoleId = insert(env.setup, "INSERT INTO sys_role (code, name, data_scope) VALUES (?, ?, ?)",
                "GW_ALERT_DEPT_MGR", "Alert Dept Manager", "DEPT");
        execute(env.setup, """
                INSERT INTO sys_role_menu (role_id, menu_id)
                SELECT ?, id FROM sys_menu WHERE permission IN (
                    'gw:alert:read','gw:alert:manage','gw:alert:resolve',
                    'gw:reconcile:read','gw:reconcile:run',
                    'gw:monitor:stream','gw:project:read','gw:key:read'
                )
                """, deptMgrRoleId);

        deptMgrAId = createUserWithRole(env.setup, "alert-mgr-a", deptA, deptMgrRoleId);
        deptMgrAToken = login(env.port, "alert-mgr-a", password);

        // Configure healthy & unhealthy providers and routes
        var pOk = call(env.port, "POST", GW + "/providers", json(
                "name", "g73-provider-ok", "protocol", "OPENAI",
                "baseUrl", "http://127.0.0.1:" + mockUpstream.actualPort(),
                "apiKey", "upstream-secret-ok", "injectStreamUsage", true, "chargeOnSafetyBlock", false,
                "timeoutMs", 3000, "supportsResponsesApi", false, "defaultHeaders", new JsonObject(), "enabled", true), adminToken);
        assertEquals(201, pOk.statusCode(), pOk.body());
        providerOkId = new JsonObject(pOk.body()).getString("id");

        var pDown = call(env.port, "POST", GW + "/providers", json(
                "name", "g73-provider-down", "protocol", "OPENAI",
                "baseUrl", "http://127.0.0.1:" + mockUpstream.actualPort(),
                "apiKey", "upstream-secret-down", "injectStreamUsage", true, "chargeOnSafetyBlock", false,
                "timeoutMs", 3000, "supportsResponsesApi", false, "defaultHeaders", new JsonObject(), "enabled", true), adminToken);
        assertEquals(201, pDown.statusCode(), pDown.body());
        providerDownId = new JsonObject(pDown.body()).getString("id");

        var rOk = call(env.port, "POST", GW + "/routes", json(
                "modelCode", "g73-ok", "displayName", "G73 OK", "routeType", "CHAT", "pricingMode", "TOKEN",
                "defaultMaxTokens", 256, "catalogVisible", true,
                "inputPriceNanoUsdPerMillionTokens", "10000000", "outputPriceNanoUsdPerMillionTokens", "20000000",
                "reasoningPriceNanoUsdPerMillionTokens", "0",
                "cacheReadPriceNanoUsdPerMillionTokens", "0", "cacheWritePriceNanoUsdPerMillionTokens", "0",
                "enabled", true,
                "targets", new JsonArray().add(new JsonObject()
                        .put("providerId", providerOkId).put("upstreamModel", "ok-model")
                        .put("weight", 100).put("priority", 1).put("enabled", true))), adminToken);
        assertEquals(201, rOk.statusCode(), rOk.body());
        routeOkId = new JsonObject(rOk.body()).getString("id");

        var rDown = call(env.port, "POST", GW + "/routes", json(
                "modelCode", "g73-down", "displayName", "G73 Down", "routeType", "CHAT", "pricingMode", "TOKEN",
                "defaultMaxTokens", 256, "catalogVisible", true,
                "inputPriceNanoUsdPerMillionTokens", "10000000", "outputPriceNanoUsdPerMillionTokens", "20000000",
                "reasoningPriceNanoUsdPerMillionTokens", "0",
                "cacheReadPriceNanoUsdPerMillionTokens", "0", "cacheWritePriceNanoUsdPerMillionTokens", "0",
                "enabled", true,
                "targets", new JsonArray().add(new JsonObject()
                        .put("providerId", providerDownId).put("upstreamModel", "down-model")
                        .put("weight", 100).put("priority", 1).put("enabled", true))), adminToken);
        assertEquals(201, rDown.statusCode(), rDown.body());
        routeDownId = new JsonObject(rDown.body()).getString("id");

        // Dept budget = 500 nanoUSD, Project budget = 500 nanoUSD, Key monthly quota = 500 nanoUSD
        var budgetRes = call(env.port, "PUT", GW + "/budgets/dept/" + deptA, json(
                "monthlyBaseBudgetNanoUsd", "500",
                "warningThresholdPct", 80,
                "selfKeyMaxMonthlyQuotaNanoUsd", "500",
                "selfKeyMaxRpm", 100,
                "selfKeyMaxTpm", 100000,
                "selfKeyMaxConcurrentJobs", 5), adminToken);
        assertEquals(200, budgetRes.statusCode(), budgetRes.body());

        projAlphaCode = "g73-proj-alpha";
        var projRes = call(env.port, "POST", GW + "/projects", json(
                "projectCode", projAlphaCode,
                "name", "G73 Alpha",
                "deptId", deptA,
                "description", null,
                "monthlyBudgetNanoUsd", "500"), adminToken);
        assertEquals(201, projRes.statusCode(), projRes.body());

        var keyRes = call(env.port, "POST", GW + "/keys", json(
                "name", "g73-key-alpha",
                "keyType", "SERVICE",
                "ownerUserId", deptMgrAId,
                "deptId", deptA,
                "projectCode", projAlphaCode,
                "allowProjectOverride", false,
                "allowedModels", new JsonArray(),
                "rpmLimit", 100,
                "tpmLimit", 100000,
                "maxConcurrentJobs", 5,
                "monthlyQuotaNanoUsd", "500",
                "totalQuotaNanoUsd", "5000",
                "expiresAt", null), adminToken);
        assertEquals(201, keyRes.statusCode(), keyRes.body());
        JsonObject keyJson = new JsonObject(keyRes.body());
        keyAlphaId = keyJson.getString("id");
        keyAlphaPlaintext = keyJson.getString("plaintextKey");

        await(env.redis.send(Request.cmd(Command.INCR).arg(env.prefix + "gw:epoch")));
        bus.publish(GwEpochService.CHANGED, new JsonObject());
        eventually(() -> getStatus(env.port, "/v1/models", keyAlphaPlaintext) == 200);
    }

    @AfterAll void stop() throws Exception {
        if (mockWebhook != null) await(mockWebhook.close());
        if (mockUpstream != null) await(mockUpstream.close());
        if (env != null) env.close();
    }

    @Test @Order(1) void ruleCrudEncryptionZeroPlaintextAndSsrfRejectionWithDefaultStrictConfig(@TempDir Path strictDir) throws Exception {
        try (var strictEnv = new TestEnvironment(strictDir)) {
            strictEnv.provisionGateway();
            execute(strictEnv.setup, "UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");

            var cfg = new HashMap<String, String>();
            cfg.put("APP_LEDGER_EXTENSION_ENABLED", "true");
            cfg.put("APP_AI_GATEWAY_EXTENSION_ENABLED", "true");
            cfg.put("APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER_KEY);
            cfg.put("APP_AI_GATEWAY_EXTENSION_RECONCILE_INTERVAL_MS", "0");
            cfg.put("APP_AI_GATEWAY_EXTENSION_ALERT_EVAL_INTERVAL_MS", "0");
            cfg.put("MYSQL_POOL_SIZE", "1");

            strictEnv.application = await(Main.start(strictEnv.config(strictEnv.port, false, cfg),
                    List.of(new LedgerAdminExtension(), new AiGatewayExtension())));

            String strictAdmin = login(strictEnv.port, "admin", strictEnv.seedPassword);
            String dA = insert(strictEnv.setup, "INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "Strict-A", null);
            String dB = insert(strictEnv.setup, "INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "Strict-B", null);
            String roleId = insert(strictEnv.setup, "INSERT INTO sys_role (code, name, data_scope) VALUES (?, ?, ?)",
                    "STRICT_DEPT_MGR", "Strict Dept Mgr", "DEPT");
            execute(strictEnv.setup, """
                    INSERT INTO sys_role_menu (role_id, menu_id)
                    SELECT ?, id FROM sys_menu WHERE permission IN ('gw:alert:read','gw:alert:manage')
                    """, roleId);
            createUserWithRole(strictEnv.setup, "strict-mgr-a", dA, roleId);
            String mgrAToken = login(strictEnv.port, "strict-mgr-a", password);

            // 1. Default WEBHOOK_ALLOW_PRIVATE=false blocks loopback and metadata SSRF targets
            var ssrfLoopback = call(strictEnv.port, "POST", GW + "/alert-rules", json(
                    "name", "Blocked Loopback", "ruleType", "DEPT_BUDGET_RATIO", "deptId", dA,
                    "thresholdPercent", 80, "webhookUrl", "http://127.0.0.1:8080/hook"), strictAdmin);
            assertEquals(400, ssrfLoopback.statusCode(), ssrfLoopback.body());

            var ssrfMeta = call(strictEnv.port, "POST", GW + "/alert-rules", json(
                    "name", "Blocked Metadata", "ruleType", "DEPT_BUDGET_RATIO", "deptId", dA,
                    "thresholdPercent", 80, "webhookUrl", "http://169.254.169.254/latest/meta-data"), strictAdmin);
            assertEquals(400, ssrfMeta.statusCode(), ssrfMeta.body());

            // 2. Non-ALL scope cannot create PROVIDER_HEALTH, RECONCILE_MISMATCH, unscoped, or other-dept rules
            assertEquals(403, call(strictEnv.port, "POST", GW + "/alert-rules", json(
                    "name", "Forbidden Provider", "ruleType", "PROVIDER_HEALTH", "thresholdPercent", 50), mgrAToken).statusCode());
            assertEquals(403, call(strictEnv.port, "POST", GW + "/alert-rules", json(
                    "name", "Forbidden Reconcile", "ruleType", "RECONCILE_MISMATCH"), mgrAToken).statusCode());
            assertEquals(403, call(strictEnv.port, "POST", GW + "/alert-rules", json(
                    "name", "Forbidden Global", "ruleType", "DEPT_BUDGET_RATIO", "thresholdPercent", 80), mgrAToken).statusCode());
            assertEquals(403, call(strictEnv.port, "POST", GW + "/alert-rules", json(
                    "name", "Forbidden DeptB", "ruleType", "DEPT_BUDGET_RATIO", "deptId", dB, "thresholdPercent", 80), mgrAToken).statusCode());

            // 3. Create valid rule with public IP webhook + secret; verify encrypted DB storage & masked response
            String rawUrl = "https://93.184.216.34/services/T123/B456/TOPSECRET?token=raw_secret_token#frag";
            String rawSecret = "super-secret-signing-key";
            var created = ok(strictEnv.port, 201, "gwCreateAlertRule", "POST", GW + "/alert-rules", json(
                    "name", "Strict DeptA Budget", "ruleType", "DEPT_BUDGET_RATIO", "severity", "CRITICAL",
                    "deptId", dA, "thresholdPercent", 85, "minSampleCount", 5, "cooldownSec", 600,
                    "webhookUrl", rawUrl, "webhookSecret", rawSecret), mgrAToken);
            String ruleId = created.getString("id");
            assertEquals("https://93.184.216.34/services/****", created.getString("webhookUrlMasked"));
            assertTrue(created.getBoolean("hasWebhookSecret"));
            String encodedResp = created.encode();
            assertFalse(encodedResp.contains("TOPSECRET"));
            assertFalse(encodedResp.contains("raw_secret_token"));
            assertFalse(encodedResp.contains(rawSecret));

            Row dbRow = await(strictEnv.setup.preparedQuery("SELECT * FROM gw_alert_rule WHERE id=?")
                    .execute(Tuple.of(Long.parseLong(ruleId)))).iterator().next();
            assertEquals(1, ((Number) dbRow.getValue("webhook_key_version")).intValue());
            String urlHex = dbRow.getBuffer("webhook_url_enc").toString(StandardCharsets.ISO_8859_1);
            String secHex = dbRow.getBuffer("webhook_secret_enc").toString(StandardCharsets.ISO_8859_1);
            assertFalse(urlHex.contains("93.184.216.34"));
            assertFalse(urlHex.contains("raw_secret_token"));
            assertFalse(secHex.contains(rawSecret));

            // 4. Update semantics: omit webhookUrl -> keep; clearWebhookSecret -> clear secret; webhookUrl="" -> clear all
            var updated1 = ok(strictEnv.port, 200, "gwUpdateAlertRule", "PUT", GW + "/alert-rules/" + ruleId, json(
                    "thresholdPercent", 90), mgrAToken);
            assertEquals(90, updated1.getInteger("thresholdPercent"));
            assertEquals("https://93.184.216.34/services/****", updated1.getString("webhookUrlMasked"));
            assertTrue(updated1.getBoolean("hasWebhookSecret"));

            var updated2 = ok(strictEnv.port, 200, "gwUpdateAlertRule", "PUT", GW + "/alert-rules/" + ruleId, json(
                    "clearWebhookSecret", true), mgrAToken);
            assertFalse(updated2.getBoolean("hasWebhookSecret"));
            assertEquals("https://93.184.216.34/services/****", updated2.getString("webhookUrlMasked"));

            var updated3 = ok(strictEnv.port, 200, "gwUpdateAlertRule", "PUT", GW + "/alert-rules/" + ruleId, json(
                    "webhookUrl", ""), mgrAToken);
            assertNull(updated3.getString("webhookUrlMasked"));
            assertFalse(updated3.getBoolean("hasWebhookSecret"));

            // Global rule created by admin is invisible to dept manager
            var globalRule = ok(strictEnv.port, 201, "gwCreateAlertRule", "POST", GW + "/alert-rules", json(
                    "name", "Global Health", "ruleType", "PROVIDER_HEALTH", "thresholdPercent", 50), strictAdmin);
            String globalRuleId = globalRule.getString("id");

            var mgrList = ok(strictEnv.port, 200, "gwListAlertRules", "GET", GW + "/alert-rules", null, mgrAToken);
            assertEquals(1L, mgrList.getLong("total"));
            assertEquals(ruleId, mgrList.getJsonArray("items").getJsonObject(0).getString("id"));

            var adminList = ok(strictEnv.port, 200, "gwListAlertRules", "GET", GW + "/alert-rules", null, strictAdmin);
            assertEquals(2L, adminList.getLong("total"));

            // Delete
            assertEquals(403, call(strictEnv.port, "DELETE", GW + "/alert-rules/" + globalRuleId, null, mgrAToken).statusCode());
            var delResp = call(strictEnv.port, "DELETE", GW + "/alert-rules/" + ruleId, null, mgrAToken);
            assertEquals(204, delResp.statusCode());
        }
    }

    @Test @Order(2) void webhookConnectivityTestHmacSignatureAndNoRedirect() throws Exception {
        recordedWebhooks.clear();
        redirectedTargetHits.set(0);

        String okUrl = "http://127.0.0.1:" + mockWebhook.actualPort() + "/hook-ok?token=secret";
        var rule = ok(env.port, 201, "gwCreateAlertRule", "POST", GW + "/alert-rules", json(
                "name", "Webhook Test Rule", "ruleType", "DEPT_BUDGET_RATIO", "deptId", deptA,
                "thresholdPercent", 99, "webhookUrl", okUrl, "webhookSecret", WEBHOOK_SECRET), adminToken);
        String ruleId = rule.getString("id");

        var testRes = ok(env.port, 200, "gwTestAlertRuleWebhook", "POST",
                GW + "/alert-rules/" + ruleId + "/test-webhook", null, adminToken);
        assertTrue(testRes.getBoolean("delivered"));
        assertEquals(200, testRes.getInteger("httpStatus"));
        assertNull(testRes.getString("errorMessage"));

        assertEquals(1, recordedWebhooks.size());
        RecordedWebhook rec = recordedWebhooks.getFirst();
        assertEquals("/hook-ok", rec.path());
        assertEquals("gw.alert.test", rec.eventHeader());
        assertEquals(hmacSha256(WEBHOOK_SECRET, rec.timestamp(), rec.rawBody()), rec.signature());

        // 302 redirect must NOT be followed and must fail
        String redirectUrl = "http://127.0.0.1:" + mockWebhook.actualPort() + "/hook-redirect";
        ok(env.port, 200, "gwUpdateAlertRule", "PUT", GW + "/alert-rules/" + ruleId, json(
                "webhookUrl", redirectUrl), adminToken);
        var redirectRes = ok(env.port, 200, "gwTestAlertRuleWebhook", "POST",
                GW + "/alert-rules/" + ruleId + "/test-webhook", null, adminToken);
        assertFalse(redirectRes.getBoolean("delivered"));
        assertEquals(302, redirectRes.getInteger("httpStatus"));
        assertEquals(0, redirectedTargetHits.get());

        // Rule without webhook -> 400
        var noHookRule = ok(env.port, 201, "gwCreateAlertRule", "POST", GW + "/alert-rules", json(
                "name", "No Webhook Rule", "ruleType", "DEPT_BUDGET_RATIO", "deptId", deptA,
                "thresholdPercent", 99), adminToken);
        assertEquals(400, call(env.port, "POST",
                GW + "/alert-rules/" + noHookRule.getString("id") + "/test-webhook", null, adminToken).statusCode());

        // Clean up test rules so Scenario 3 controls exact rule set
        assertEquals(204, call(env.port, "DELETE", GW + "/alert-rules/" + ruleId, null, adminToken).statusCode());
        assertEquals(204, call(env.port, "DELETE", GW + "/alert-rules/" + noHookRule.getString("id"), null, adminToken).statusCode());
    }

    @Test @Order(3) void multiRuleEvaluationDedupCooldownSseAndEventTransitions() throws Exception {
        recordedWebhooks.clear();

        // 1. Trigger 1 real chat request billing 450 nanoUSD (15 input * 10_000_000/1e6 + 15 output * 20_000_000/1e6 = 450)
        // This hits 90% (>= 80%) of deptA budget (500), projAlpha budget (500), and keyAlpha monthly quota (500).
        String okReqId = UUID.randomUUID().toString();
        usageEvents.put(okReqId, new CompletableFuture<>());
        var chatResp = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + "/v1/chat/completions"))
                .header("X-Request-Id", okReqId)
                .header("Authorization", "Bearer " + keyAlphaPlaintext)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(new JsonObject()
                        .put("model", "g73-ok")
                        .put("messages", new JsonArray().add(new JsonObject().put("role", "user").put("content", "hi")))
                        .encode()))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, chatResp.statusCode(), chatResp.body());
        usageEvents.get(okReqId).get(5, TimeUnit.SECONDS);
        eventually(() -> Long.parseLong(sqlValue(env.setup,
                "SELECT COUNT(*) FROM gw_usage_log WHERE request_id=?", okReqId)) == 1L);

        // Flush batch into ledger as well so DeptMonthlySnapshot reflects 450 nanoUSD spent
        eventually(() -> {
            String spent = sqlValue(env.setup, """
                    SELECT COALESCE(SUM(billed_nano_usd), 0) FROM gw_ledger_batch WHERE dept_id=? AND status='POSTED'
                    """, Long.parseLong(deptA));
            return Long.parseLong(spent) >= 450L;
        });

        // 2. Trigger 5 failing requests against g73-down (providerDown returns 502) -> recent 1h failure rate = 100% >= 50%
        for (int i = 0; i < 5; i++) {
            String failReqId = UUID.randomUUID().toString();
            usageEvents.put(failReqId, new CompletableFuture<>());
            var failResp = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + "/v1/chat/completions"))
                    .header("X-Request-Id", failReqId)
                    .header("Authorization", "Bearer " + keyAlphaPlaintext)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.ofString(new JsonObject()
                            .put("model", "g73-down")
                            .put("messages", new JsonArray().add(new JsonObject().put("role", "user").put("content", "fail")))
                            .encode()))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(failResp.statusCode() >= 400);
            usageEvents.get(failReqId).get(5, TimeUnit.SECONDS);
        }
        eventually(() -> Long.parseLong(sqlValue(env.setup,
                "SELECT COUNT(*) FROM gw_usage_log WHERE provider_id=? AND status_code >= 400",
                Long.parseLong(providerDownId))) >= 5L);

        // 3. Create 4 enabled alert rules with webhook
        String hookUrl = "http://127.0.0.1:" + mockWebhook.actualPort() + "/hook-ok";
        ok(env.port, 201, "gwCreateAlertRule", "POST", GW + "/alert-rules", json(
                "name", "DeptA 80%", "ruleType", "DEPT_BUDGET_RATIO", "deptId", deptA,
                "thresholdPercent", 80, "cooldownSec", 3600, "webhookUrl", hookUrl, "webhookSecret", WEBHOOK_SECRET), adminToken);
        ok(env.port, 201, "gwCreateAlertRule", "POST", GW + "/alert-rules", json(
                "name", "ProjAlpha 80%", "ruleType", "PROJECT_BUDGET_RATIO", "projectCode", projAlphaCode,
                "thresholdPercent", 80, "cooldownSec", 3600, "webhookUrl", hookUrl, "webhookSecret", WEBHOOK_SECRET), adminToken);
        ok(env.port, 201, "gwCreateAlertRule", "POST", GW + "/alert-rules", json(
                "name", "KeyAlpha 80%", "ruleType", "KEY_QUOTA_RATIO", "virtualKeyId", keyAlphaId,
                "thresholdPercent", 80, "cooldownSec", 3600, "webhookUrl", hookUrl, "webhookSecret", WEBHOOK_SECRET), adminToken);
        ok(env.port, 201, "gwCreateAlertRule", "POST", GW + "/alert-rules", json(
                "name", "ProviderDown Health", "ruleType", "PROVIDER_HEALTH", "providerId", providerDownId,
                "severity", "CRITICAL", "thresholdPercent", 50, "minSampleCount", 5, "cooldownSec", 3600,
                "webhookUrl", hookUrl, "webhookSecret", WEBHOOK_SECRET), adminToken);

        // 4. Open SSE streams for ALL (admin) and DEPT (deptMgrA)
        String adminTicket = ok(env.port, 201, "gwIssueMonitorTicket", "POST", GW + "/monitor/ticket", null, adminToken).getString("ticket");
        String deptTicket = ok(env.port, 201, "gwIssueMonitorTicket", "POST", GW + "/monitor/ticket", null, deptMgrAToken).getString("ticket");
        var adminAlerts = new CopyOnWriteArrayList<JsonObject>();
        var deptAlerts = new CopyOnWriteArrayList<JsonObject>();
        try (var adminSse = openAlertSse(adminTicket, adminAlerts);
             var deptSse = openAlertSse(deptTicket, deptAlerts)) {
            eventually(() -> adminSse.connected && deptSse.connected);

            // 5. Evaluate alerts -> 4 triggered
            var eval1 = ok(env.port, 200, "gwEvaluateAlerts", "POST", GW + "/alerts/evaluate", null, adminToken);
            assertEquals(4, eval1.getInteger("evaluatedRules"));
            assertEquals(4, eval1.getInteger("triggeredEvents"));
            assertEquals(0, eval1.getInteger("suppressedEvents"));

            // Verify SSE isolation: ALL receives all 4 (including global PROVIDER_HEALTH), DEPT receives only 3 deptA alerts
            eventually(() -> adminAlerts.size() == 4 && deptAlerts.size() == 3);
            Thread.sleep(200);
            assertEquals(4, adminAlerts.size());
            assertEquals(3, deptAlerts.size());
            assertTrue(deptAlerts.stream().noneMatch(ev -> "PROVIDER_HEALTH".equals(ev.getJsonObject("data").getString("ruleType"))));

            // Verify async webhook deliveries completed and DB updated to DELIVERED
            eventually(() -> {
                var page = ok(env.port, 200, "gwListAlertEvents", "GET", GW + "/alert-events?pageSize=20", null, adminToken);
                JsonArray items = page.getJsonArray("items");
                return items.size() == 4 && items.stream().map(JsonObject.class::cast)
                        .allMatch(it -> "DELIVERED".equals(it.getString("webhookStatus"))
                                && Integer.valueOf(200).equals(it.getInteger("webhookHttpStatus")));
            });
            assertEquals(4, recordedWebhooks.size());
            for (RecordedWebhook rw : recordedWebhooks) {
                assertEquals("gw.alert.triggered", rw.eventHeader());
                assertEquals(hmacSha256(WEBHOOK_SECRET, rw.timestamp(), rw.rawBody()), rw.signature());
            }

            // 6. Immediate re-evaluation hits cooldown suppression
            var eval2 = ok(env.port, 200, "gwEvaluateAlerts", "POST", GW + "/alerts/evaluate", null, adminToken);
            assertEquals(4, eval2.getInteger("evaluatedRules"));
            assertEquals(0, eval2.getInteger("triggeredEvents"));
            assertEquals(4, eval2.getInteger("suppressedEvents"));

            // 7. Alert event list DataScope isolation & status state machine
            var deptEventsPage = ok(env.port, 200, "gwListAlertEvents", "GET", GW + "/alert-events?pageSize=20", null, deptMgrAToken);
            assertEquals(3L, deptEventsPage.getLong("total"));
            var adminEventsPage = ok(env.port, 200, "gwListAlertEvents", "GET", GW + "/alert-events?pageSize=20", null, adminToken);
            assertEquals(4L, adminEventsPage.getLong("total"));

            String globalEventId = adminEventsPage.getJsonArray("items").stream()
                    .map(JsonObject.class::cast)
                    .filter(it -> "PROVIDER_HEALTH".equals(it.getString("ruleType")))
                    .findFirst().orElseThrow().getString("id");
            String deptEventId = deptEventsPage.getJsonArray("items").getJsonObject(0).getString("id");

            // Dept manager cannot transition global event
            assertEquals(403, call(env.port, "POST", GW + "/alert-events/" + globalEventId + "/status",
                    json("status", "ACKNOWLEDGED").encode(), deptMgrAToken).statusCode());

            // OPEN -> ACKNOWLEDGED
            var acked = ok(env.port, 200, "gwUpdateAlertEventStatus", "POST",
                    GW + "/alert-events/" + deptEventId + "/status", json("status", "ACKNOWLEDGED"), deptMgrAToken);
            assertEquals("ACKNOWLEDGED", acked.getString("status"));
            assertNotNull(acked.getString("acknowledgedBy"));
            assertNotNull(acked.getString("acknowledgedAt"));

            // ACKNOWLEDGED -> ACKNOWLEDGED -> 409
            assertEquals(409, call(env.port, "POST", GW + "/alert-events/" + deptEventId + "/status",
                    json("status", "ACKNOWLEDGED").encode(), deptMgrAToken).statusCode());

            // ACKNOWLEDGED -> RESOLVED
            var resolved = ok(env.port, 200, "gwUpdateAlertEventStatus", "POST",
                    GW + "/alert-events/" + deptEventId + "/status",
                    json("status", "RESOLVED", "resolutionNote", "Budget adjusted"), deptMgrAToken);
            assertEquals("RESOLVED", resolved.getString("status"));
            assertNotNull(resolved.getString("resolvedBy"));
            assertNotNull(resolved.getString("resolvedAt"));
            assertEquals("Budget adjusted", resolved.getString("resolutionNote"));

            // RESOLVED -> RESOLVED / ACKNOWLEDGED -> 409
            assertEquals(409, call(env.port, "POST", GW + "/alert-events/" + deptEventId + "/status",
                    json("status", "RESOLVED").encode(), deptMgrAToken).statusCode());
            assertEquals(409, call(env.port, "POST", GW + "/alert-events/" + deptEventId + "/status",
                    json("status", "ACKNOWLEDGED").encode(), deptMgrAToken).statusCode());
        }
    }

    @Test @Order(4) void reconcileBalancedAndMismatchTriggersAlertAndWebhook() throws Exception {
        recordedWebhooks.clear();

        // 1. Non-ALL role (even with gw:reconcile:read / gw:reconcile:run) receives 403
        assertEquals(403, call(env.port, "GET", GW + "/reconcile/runs", null, deptMgrAToken).statusCode());
        assertEquals(403, call(env.port, "POST", GW + "/reconcile/runs", null, deptMgrAToken).statusCode());

        // 2. Clean ledger reconciliation returns BALANCED
        var run1 = ok(env.port, 201, "gwTriggerReconcileRun", "POST", GW + "/reconcile/runs", null, adminToken);
        assertEquals("BALANCED", run1.getString("status"));
        assertTrue(run1.getBoolean("balanced"));
        assertEquals(0, run1.getInteger("trialMismatchCount"));
        assertEquals(0, run1.getInteger("balanceMismatchCount"));
        assertEquals(0, run1.getInteger("frozenMismatchCount"));
        assertNotNull(run1.getJsonObject("report"));
        assertNotNull(run1.getString("finishedAt"));

        var runsPage = ok(env.port, 200, "gwListReconcileRuns", "GET",
                GW + "/reconcile/runs?status=BALANCED&triggerType=MANUAL&page=1&size=10", null, adminToken);
        assertTrue(runsPage.getLong("total") >= 1L);
        assertEquals(run1.getString("id"), runsPage.getJsonArray("items").getJsonObject(0).getString("id"));

        // 3. Create RECONCILE_MISMATCH rule with webhook
        String hookUrl = "http://127.0.0.1:" + mockWebhook.actualPort() + "/hook-ok";
        ok(env.port, 201, "gwCreateAlertRule", "POST", GW + "/alert-rules", json(
                "name", "Ledger Reconcile Mismatch", "ruleType", "RECONCILE_MISMATCH",
                "severity", "CRITICAL", "cooldownSec", 3600,
                "webhookUrl", hookUrl, "webhookSecret", WEBHOOK_SECRET), adminToken);

        // 4. Inject 1-unit balance discrepancy directly into ledger_account in isolated test DB
        execute(env.setup, """
                UPDATE ledger_account
                SET balance = balance + 1
                WHERE ledger_code = 'AI_GATEWAY'
                ORDER BY id ASC LIMIT 1
                """);

        // 5. Trigger reconcile -> MISMATCH + auto RECONCILE_MISMATCH alert + DELIVERED webhook
        var run2 = ok(env.port, 201, "gwTriggerReconcileRun", "POST", GW + "/reconcile/runs", null, adminToken);
        assertEquals("MISMATCH", run2.getString("status"));
        assertFalse(run2.getBoolean("balanced"));
        assertTrue(run2.getInteger("balanceMismatchCount") >= 1);
        assertTrue(run2.getJsonObject("report").getJsonArray("balanceMismatches").size() >= 1);

        eventually(() -> {
            var evPage = ok(env.port, 200, "gwListAlertEvents", "GET",
                    GW + "/alert-events?ruleType=RECONCILE_MISMATCH&pageSize=10", null, adminToken);
            JsonArray items = evPage.getJsonArray("items");
            if (items.isEmpty()) return false;
            JsonObject ev = items.getJsonObject(0);
            return "DELIVERED".equals(ev.getString("webhookStatus"))
                    && Integer.valueOf(200).equals(ev.getInteger("webhookHttpStatus"))
                    && ev.getString("deptId") == null;
        });

        assertTrue(recordedWebhooks.stream().anyMatch(rw ->
                "gw.alert.triggered".equals(rw.eventHeader())
                        && rw.rawBody().contains("RECONCILE_MISMATCH")));
    }

    private void handleUpstream(HttpServerRequest request) {
        request.bodyHandler(body -> {
            JsonObject json = body.toJsonObject();
            String model = json.getString("model", "");
            if ("down-model".equals(model)) {
                request.response().setStatusCode(502).end("upstream error");
                return;
            }
            request.response().putHeader("Content-Type", "application/json").end(new JsonObject()
                    .put("id", "chatcmpl-g73")
                    .put("model", model)
                    .put("choices", new JsonArray().add(new JsonObject()
                            .put("index", 0)
                            .put("message", new JsonObject().put("role", "assistant").put("content", "ok"))
                            .put("finish_reason", "stop")))
                    .put("usage", new JsonObject().put("prompt_tokens", 15).put("completion_tokens", 15).put("total_tokens", 30))
                    .encode());
        });
    }

    private void handleWebhook(HttpServerRequest request) {
        request.bodyHandler(body -> {
            if ("/hook-redirect".equals(request.path())) {
                request.response().setStatusCode(302)
                        .putHeader("Location", "http://127.0.0.1:" + mockWebhook.actualPort() + "/redirected-target")
                        .end();
                return;
            }
            if ("/redirected-target".equals(request.path())) {
                redirectedTargetHits.incrementAndGet();
                request.response().setStatusCode(200).end("should not be reached");
                return;
            }
            recordedWebhooks.add(new RecordedWebhook(
                    request.path(),
                    request.getHeader("X-GW-Alert-Event"),
                    request.getHeader("X-GW-Timestamp"),
                    request.getHeader("X-GW-Signature"),
                    body.toString(StandardCharsets.UTF_8)));
            request.response().setStatusCode(200).putHeader("Content-Type", "application/json").end("{\"ok\":true}");
        });
    }

    private SseHandle openAlertSse(String ticket, List<JsonObject> alertSink) {
        var handle = new SseHandle();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + GW + "/monitor/stream?ticket=" + ticket))
                .GET().build();
        http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream()).thenAccept(resp -> {
            if (resp.statusCode() != 200) return;
            handle.stream = resp.body();
            Thread.ofVirtual().start(() -> {
                try (var reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith(": connected")) {
                            handle.connected = true;
                        } else if (line.startsWith("data: ")) {
                            JsonObject envelope = new JsonObject(line.substring(6));
                            if ("gw.alert.triggered".equals(envelope.getString("type"))) {
                                alertSink.add(envelope);
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            });
        });
        return handle;
    }

    private static final class SseHandle implements AutoCloseable {
        volatile boolean connected;
        volatile InputStream stream;

        @Override public void close() {
            if (stream != null) try { stream.close(); } catch (Exception ignored) {}
        }
    }

    private JsonObject ok(int port, int expectedStatus, String opId, String method, String path, Object body, String token) throws Exception {
        String raw = body instanceof JsonObject obj ? obj.encode() : (String) body;
        HttpResponse<String> resp = call(port, method, path, raw, token);
        assertEquals(expectedStatus, resp.statusCode(), opId + ": " + resp.body());
        JsonObject payload = new JsonObject(resp.body());
        contract.validateResponse(ops.get(opId), payload);
        return payload;
    }

    private int getStatus(int port, String path, String bearer) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + bearer)
                .timeout(Duration.ofSeconds(5))
                .GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private HttpResponse<String> call(int port, String method, String path, Object body, String token) throws Exception {
        String raw = body instanceof JsonObject obj ? obj.encode() : (String) body;
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        if (raw != null) {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(raw));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String login(int port, String username, String pass) throws Exception {
        var resp = call(port, "POST", API + "/auth/login",
                new JsonObject().put("username", username).put("password", pass).encode(), null);
        assertEquals(201, resp.statusCode(), resp.body());
        return new JsonObject(resp.body()).getString("accessToken");
    }

    private String createUserWithRole(Pool pool, String username, String deptId, String roleId) throws Exception {
        String hash = BCrypt.hashpw(password, BCrypt.gensalt(4));
        String userId = insert(pool, """
                INSERT INTO sys_user (username, nickname, dept_id, password_hash)
                VALUES (?, ?, ?, ?)
                """, username, username, Long.parseLong(deptId), hash);
        execute(pool, "INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?)",
                Long.parseLong(userId), Long.parseLong(roleId));
        return userId;
    }

    private static String insert(Pool pool, String sql, Object... args) throws Exception {
        var res = await(pool.preparedQuery(sql).execute(Tuple.from(args)));
        return Long.toString(res.property(MySQLClient.LAST_INSERTED_ID));
    }

    private static void execute(Pool pool, String sql, Object... args) throws Exception {
        await(pool.preparedQuery(sql).execute(Tuple.from(args)));
    }

    private static String sqlValue(Pool pool, String sql, Object... args) throws Exception {
        var rows = await(pool.preparedQuery(sql).execute(Tuple.from(args)));
        return rows.iterator().next().getValue(0).toString();
    }

    private static JsonObject json(Object... kv) {
        JsonObject obj = new JsonObject();
        for (int i = 0; i < kv.length; i += 2) {
            obj.put((String) kv[i], kv[i + 1]);
        }
        return obj;
    }

    private static String hmacSha256(String secret, String timestamp, String body) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
        return "sha256=" + HexFormat.of().formatHex(digest);
    }

    @FunctionalInterface
    private interface Check {
        boolean test() throws Exception;
    }

    private static void eventually(Check check) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (true) {
            try {
                if (check.test()) return;
            } catch (AssertionError | Exception ignored) {
                if (System.currentTimeMillis() >= deadline) throw ignored;
            }
            if (System.currentTimeMillis() >= deadline) {
                fail("Timed out waiting for condition");
            }
            Thread.sleep(50);
        }
    }
}
