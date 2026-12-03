package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.adminplatform.http.Contract;
import io.ledger.core.LedgerFacade;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mindrot.jbcrypt.BCrypt;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class GatewayG64HttpTest {
    private static final String API = "/api/v1";
    private static final String GW = API + "/gw";
    private static final String MASTER_KEY = TestEnvironment.randomGatewayMasterKey();
    private static final String UPSTREAM_SECRET = "g64-secret-upstream-token";

    @TempDir static Path artifacts;
    private final Contract contract = new Contract();
    private final Map<String, Contract.Operation> ops = contract.operations().stream()
            .filter(op -> op.id().equals("listGwCatalogModels") || op.path().startsWith("/api/v1/gw/approvals"))
            .collect(Collectors.toMap(Contract.Operation::id, op -> op));
    private final Set<String> covered = new HashSet<>();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final String password = UUID.randomUUID().toString();

    private TestEnvironment env;
    private LedgerFacade ledger;
    private String adminToken;
    private String deptA;
    private String deptAChild;
    private String deptB;
    private String operatorAId;
    private String operatorAToken;
    private String operatorBId;
    private String operatorBToken;
    private String reviewerAToken;
    private String noPermToken;
    private String providerId;

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        execute("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");

        var observer = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                ledger = context.getService(LedgerFacade.class).orElseThrow();
            }
        };
        var cfg = new HashMap<String, String>();
        cfg.put("APP_LEDGER_EXTENSION_ENABLED", "true");
        cfg.put("APP_AI_GATEWAY_EXTENSION_ENABLED", "true");
        cfg.put("APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER_KEY);
        cfg.put("APP_AI_GATEWAY_EXTENSION_SNAPSHOT_REFRESH_MS", "200");
        cfg.put("HTTP_TIMEOUT_MS", "20000");
        cfg.put("MYSQL_POOL_SIZE", "2");

        env.application = await(Main.start(env.config(env.port, false, cfg),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), observer)));

        adminToken = login("admin", env.seedPassword);
        deptA = insert("INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "Engineering", null);
        deptAChild = insert("INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "AI-Team", deptA);
        deptB = insert("INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "Finance", null);

        operatorAId = createUser("op-a", deptA, "OPERATOR");
        operatorAToken = login("op-a", password);

        operatorBId = createUser("op-b", deptB, "OPERATOR");
        operatorBToken = login("op-b", password);

        String reviewerAId = createUser("rev-a", deptA, null);
        String revRoleId = insert("INSERT INTO sys_role (code, name, data_scope) VALUES (?, ?, ?)",
                "GW_DEPT_REVIEWER", "Dept Reviewer", "DEPT");
        execute("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?)", reviewerAId, revRoleId);
        execute("""
                INSERT INTO sys_role_menu (role_id, menu_id)
                SELECT ?, id FROM sys_menu WHERE permission IN ('gw:approval:read','gw:approval:create','gw:approval:review')
                """, revRoleId);
        reviewerAToken = login("rev-a", password);

        createUser("no-perm", deptA, null);
        noPermToken = login("no-perm", password);

        var pRes = call("POST", GW + "/providers", json(
                "name", "openai-g64", "protocol", "OPENAI", "baseUrl", "http://127.0.0.1:1",
                "apiKey", UPSTREAM_SECRET, "injectStreamUsage", true, "chargeOnSafetyBlock", false,
                "timeoutMs", 2000, "defaultHeaders", new JsonObject(), "enabled", true), adminToken);
        assertStatus(201, pRes);
        providerId = new JsonObject(pRes.body()).getString("id");
    }

    @AfterAll void stop() throws Exception {
        try {
            if (adminToken != null) {
                assertEquals(7, ops.size());
                assertEquals(ops.keySet(), covered, "All 7 G6-4 operations must be contract-validated");
            }
        } finally {
            if (env != null) env.close();
        }
    }

    @Test @Order(1) void catalogListsOnlyEnabledVisibleModelsWithoutUpstreamSecretsAndSupportsFilters() throws Exception {
        var chatTier = json(
                "longContextThresholdTokens", 32000,
                "inputPriceNanoUsd", "2000000",
                "outputPriceNanoUsd", "4000000",
                "reasoningPriceNanoUsd", "6000000",
                "cacheReadPriceNanoUsd", "500000",
                "cacheWritePriceNanoUsd", "1250000");
        createRoute("cat-chat-vision", "模型-视觉旗舰", "CHAT", true, true, "支持多模态识图与工具调用",
                json("vision", true, "tools", true, "thinking", false), 128000, 8192, chatTier);
        createRoute("cat-embed-1", "向量模型", "EMBEDDING", true, true, "高性能中文向量检索",
                json("streaming", false), 8192, null, null);
        createRoute("cat-hidden", "隐藏模型", "CHAT", true, false, "不应出现在广场",
                json("vision", true), 4096, 1024, null);
        createRoute("cat-disabled", "停用模型", "CHAT", false, true, "已停用不应出现",
                json("vision", true), 4096, 1024, null);

        // Insert recent 1h usage logs (2 succeeded with TTFT 120/180ms, 1 failed) + 1 stale log (> 2h ago)
        execute("""
                INSERT INTO gw_usage_log
                (request_id,virtual_key_id,owner_user_id,dept_id,route_id,provider_id,route_type,inbound_protocol,
                 upstream_protocol,transcoded,model_code,upstream_model,is_stream,status_code,error_code,
                 input_tokens,output_tokens,reasoning_tokens,cache_read_tokens,cache_write_tokens,usage_estimated,
                 billed_nano_usd,upstream_cost_nano_usd,ttft_ms,latency_ms,client_ip,created_at,api_surface)
                VALUES
                ('g64-h1',1,1,1,1,?,'CHAT','OPENAI','OPENAI',0,'cat-chat-vision','up-cat-chat-vision',1,200,NULL,10,20,0,0,0,0,50,25,120,300,'127.0.0.1',UTC_TIMESTAMP(3) - INTERVAL 10 MINUTE,'CHAT_COMPLETIONS'),
                ('g64-h2',1,1,1,1,?,'CHAT','ANTHROPIC','OPENAI',1,'cat-chat-vision','up-cat-chat-vision',1,200,NULL,10,20,0,0,0,0,50,25,180,350,'127.0.0.1',UTC_TIMESTAMP(3) - INTERVAL 5 MINUTE,'MESSAGES'),
                ('g64-h3',1,1,1,1,?,'CHAT','OPENAI','OPENAI',0,'cat-chat-vision','up-cat-chat-vision',0,502,'UPSTREAM_ERROR',0,0,0,0,0,0,0,0,NULL,400,'127.0.0.1',UTC_TIMESTAMP(3) - INTERVAL 2 MINUTE,'CHAT_COMPLETIONS'),
                ('g64-old',1,1,1,1,?,'CHAT','OPENAI','OPENAI',0,'cat-chat-vision','up-cat-chat-vision',1,200,NULL,10,20,0,0,0,0,50,25,999,1100,'127.0.0.1',UTC_TIMESTAMP(3) - INTERVAL 2 HOUR,'CHAT_COMPLETIONS')
                """, providerId, providerId, providerId, providerId);

        // Wait briefly for snapshot refresh so `available` reflects newly created routes
        HttpResponse<String> opRes = null;
        JsonArray allModels = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            opRes = call("GET", GW + "/catalog/models", null, operatorAToken);
            assertStatus(200, opRes);
            allModels = new JsonArray(opRes.body());
            boolean ready = allModels.stream().map(JsonObject.class::cast)
                    .filter(m -> "cat-chat-vision".equals(m.getString("modelCode")))
                    .anyMatch(m -> Boolean.TRUE.equals(m.getBoolean("available")));
            if (ready) break;
            Thread.sleep(100);
        }
        assertNotNull(opRes);
        String rawBody = opRes.body();
        contract.validateResponse(ops.get("listGwCatalogModels"), allModels);
        covered.add("listGwCatalogModels");

        Map<String, JsonObject> byCode = new HashMap<>();
        for (int i = 0; i < allModels.size(); i++) {
            JsonObject m = allModels.getJsonObject(i);
            byCode.put(m.getString("modelCode"), m);
        }
        assertTrue(byCode.containsKey("cat-chat-vision"));
        assertTrue(byCode.containsKey("cat-embed-1"));
        assertFalse(byCode.containsKey("cat-hidden"));
        assertFalse(byCode.containsKey("cat-disabled"));

        // Assert OPERATOR (SELF scope) receives desensitized pricing, tieredPricing, protocols, availability & 1h health
        JsonObject chatModel = byCode.get("cat-chat-vision");
        assertEquals("1000000", chatModel.getString("inputPriceNanoUsd"));
        assertEquals("2000000", chatModel.getString("outputPriceNanoUsd"));
        assertEquals("3000000", chatModel.getString("reasoningPriceNanoUsd"));
        assertEquals("250000", chatModel.getString("cacheReadPriceNanoUsd"));
        assertEquals("500000", chatModel.getString("cacheWritePriceNanoUsd"));
        assertNull(chatModel.getValue("unitPriceNanoUsd"));
        assertEquals(chatTier, chatModel.getJsonObject("tieredPricing"));
        assertEquals(List.of("OPENAI", "OPENAI_RESPONSES", "ANTHROPIC", "GEMINI"),
                chatModel.getJsonArray("supportedProtocols").getList());
        assertEquals(Boolean.TRUE, chatModel.getBoolean("available"));
        assertEquals(3, chatModel.getInteger("recentRequestCount1h"));
        assertEquals(66.67, chatModel.getDouble("recentSuccessRatePct1h"), 0.01);
        assertEquals(150, chatModel.getInteger("recentAvgTtftMs1h"));

        JsonObject embedModel = byCode.get("cat-embed-1");
        assertNull(embedModel.getValue("tieredPricing"));
        assertEquals(List.of("OPENAI", "GEMINI"), embedModel.getJsonArray("supportedProtocols").getList());
        assertEquals(0, embedModel.getInteger("recentRequestCount1h"));
        assertNull(embedModel.getValue("recentSuccessRatePct1h"));
        assertNull(embedModel.getValue("recentAvgTtftMs1h"));

        // Must never leak upstream fields or secrets
        for (String forbidden : List.of("providerId", "baseUrl", "upstreamModel", "apiKey", UPSTREAM_SECRET, "upstreamCost")) {
            assertFalse(rawBody.contains(forbidden), "Catalog leaked forbidden token: " + forbidden);
        }

        // routeType filter
        var embedRes = call("GET", GW + "/catalog/models?routeType=EMBEDDING", null, operatorAToken);
        assertStatus(200, embedRes);
        var embedList = new JsonArray(embedRes.body());
        contract.validateResponse(ops.get("listGwCatalogModels"), embedList);
        assertEquals(1, embedList.size());
        assertEquals("cat-embed-1", embedList.getJsonObject(0).getString("modelCode"));

        // keyword filter (matches description & displayName & modelCode)
        var kwRes = call("GET", GW + "/catalog/models?keyword=%E8%AF%86%E5%9B%BE", null, operatorAToken);
        assertStatus(200, kwRes);
        var kwList = new JsonArray(kwRes.body());
        assertEquals(1, kwList.size());
        assertEquals("cat-chat-vision", kwList.getJsonObject(0).getString("modelCode"));

        // capability filter
        var capRes = call("GET", GW + "/catalog/models?capability=tools", null, operatorAToken);
        assertStatus(200, capRes);
        var capList = new JsonArray(capRes.body());
        assertEquals(1, capList.size());
        assertEquals("cat-chat-vision", capList.getJsonObject(0).getString("modelCode"));

        // User without gw:catalog:read gets 403
        assertStatus(403, call("GET", GW + "/catalog/models", null, noPermToken));
    }

    @Test @Order(2) void deptBudgetTopUpApprovalPostsToLedgerAndReconciles() throws Exception {
        // Initialize deptA budget policy so snapshot/budget view exists
        assertStatus(200, call("PUT", GW + "/budgets/dept/" + deptA,
                json("monthlyBaseBudgetNanoUsd", "1000000000", "warningThresholdPct", 80,
                        "selfKeyMaxMonthlyQuotaNanoUsd", "500000000", "selfKeyMaxRpm", 30,
                        "selfKeyMaxTpm", 60000, "selfKeyMaxConcurrentJobs", 2),
                adminToken));

        var createBody = json("requestType", "DEPT_BUDGET_TOP_UP", "deptId", deptA,
                "targetKeyId", null,
                "payload", json("amountNanoUsd", "2500000000"),
                "reason", "Q4 peak GPU budget expansion");
        var created = ok(201, "createGwApproval", "POST", "/approvals", createBody, operatorAToken);
        String approvalId = created.getString("id");
        assertTrue(created.getString("requestNo").startsWith("APR-"));
        assertTrue(created.getString("requestNo").length() <= 40);
        assertEquals("PENDING", created.getString("status"));
        assertEquals(operatorAId, created.getString("applicantUserId"));

        // Operator cannot query PENDING_REVIEW
        assertStatus(403, call("GET", GW + "/approvals?scope=PENDING_REVIEW", null, operatorAToken));

        // Admin sees it in PENDING_REVIEW
        var pendingPage = ok(200, "listGwApprovals", "GET", "/approvals?scope=PENDING_REVIEW&size=10", null, adminToken);
        assertTrue(pendingPage.getJsonArray("items").stream().map(JsonObject.class::cast)
                .anyMatch(item -> approvalId.equals(item.getString("id"))));

        // Operator cannot approve
        assertStatus(403, call("POST", GW + "/approvals/" + approvalId + "/approve", json("reviewComment", "self-ok"), operatorAToken));

        // Admin approves
        long epochBefore = epoch();
        var approveRes = call("POST", GW + "/approvals/" + approvalId + "/approve",
                json("reviewComment", "Approved for Q4 traffic"), adminToken);
        assertStatus(200, approveRes);
        assertEquals("no-store", approveRes.headers().firstValue("Cache-Control").orElseThrow());
        var approveJson = new JsonObject(approveRes.body());
        contract.validateResponse(ops.get("approveGwApproval"), approveJson);
        covered.add("approveGwApproval");

        var approved = approveJson.getJsonObject("approval");
        assertEquals("APPROVED", approved.getString("status"));
        assertNull(approveJson.getValue("issuedPlaintextKey"));
        var exec = approved.getJsonObject("executionResult");
        assertNotNull(exec.getString("ledgerTransactionId"));
        assertEquals("2500000000", exec.getString("amountNanoUsd"));
        assertEquals(epochBefore + 1, epoch());

        // Verify department budget increased (1B initial + 2.5B top-up = 3.5B)
        var budgetsRes = call("GET", GW + "/budgets?deptId=" + deptA, null, adminToken);
        assertStatus(200, budgetsRes);
        var budgetItem = new JsonObject(budgetsRes.body()).getJsonArray("items").getJsonObject(0);
        assertEquals("3500000000", budgetItem.getString("budgetLimitNanoUsd"));

        // Verify 3-way reconciliation
        assertTrue(await(ledger.reconciliation().reconcile("AI_GATEWAY")).balanced());

        // Re-approving returns 409 and does NOT double-credit ledger
        assertStatus(409, call("POST", GW + "/approvals/" + approvalId + "/approve", json(), adminToken));
        var budgetsAfter = new JsonObject(call("GET", GW + "/budgets?deptId=" + deptA, null, adminToken).body())
                .getJsonArray("items").getJsonObject(0);
        assertEquals("3500000000", budgetsAfter.getString("budgetLimitNanoUsd"));
    }

    @Test @Order(3) void keyQuotaAdjustUpdatesVirtualKeyAndBumpsEpoch() throws Exception {
        // Operator creates own personal key
        var keyRes = call("POST", GW + "/keys", json(
                "keyType", "PERSONAL", "ownerUserId", operatorAId, "deptId", deptA, "name", "op-a-personal",
                "allowedModels", new JsonArray(), "expiresAt", null,
                "rpmLimit", 10, "tpmLimit", 10000, "maxConcurrentJobs", 1,
                "monthlyQuotaNanoUsd", "100000000", "totalQuotaNanoUsd", "200000000"), operatorAToken);
        assertStatus(201, keyRes);
        String keyId = new JsonObject(keyRes.body()).getString("id");

        var createBody = json("requestType", "KEY_QUOTA_ADJUST", "deptId", deptA, "targetKeyId", keyId,
                "payload", json("monthlyQuotaNanoUsd", "900000000", "totalQuotaNanoUsd", "5000000000"),
                "reason", "Need higher monthly quota for eval batch");
        var created = ok(201, "createGwApproval", "POST", "/approvals", createBody, operatorAToken);
        String approvalId = created.getString("id");

        long epochBefore = epoch();
        var approveRes = call("POST", GW + "/approvals/" + approvalId + "/approve",
                json("reviewComment", "Quota approved"), reviewerAToken);
        assertStatus(200, approveRes);
        var approveJson = new JsonObject(approveRes.body());
        contract.validateResponse(ops.get("approveGwApproval"), approveJson);
        assertEquals("APPROVED", approveJson.getJsonObject("approval").getString("status"));
        assertEquals(epochBefore + 1, epoch());

        Row keyRow = row("SELECT monthly_quota_nano_usd, total_quota_nano_usd FROM gw_virtual_key WHERE id=?", keyId);
        assertEquals(900000000L, keyRow.getLong("monthly_quota_nano_usd"));
        assertEquals(5000000000L, keyRow.getLong("total_quota_nano_usd"));
    }

    @Test @Order(4) void serviceKeyIssueReturnsPlaintextOnceNeverPersistsItAndKeyAuthenticatesDataPlane() throws Exception {
        var payload = json(
                "ownerUserId", operatorAId,
                "name", "ci-service-key",
                "allowedModels", new JsonArray().add("cat-chat-vision"),
                "rpmLimit", 60,
                "tpmLimit", 120000,
                "maxConcurrentJobs", 4,
                "monthlyQuotaNanoUsd", "2000000000",
                "totalQuotaNanoUsd", null,
                "expiresAt", null);
        var created = ok(201, "createGwApproval", "POST", "/approvals",
                json("requestType", "SERVICE_KEY_ISSUE", "deptId", deptA, "targetKeyId", null,
                        "payload", payload, "reason", "CI pipeline needs service key"),
                operatorAToken);
        String approvalId = created.getString("id");

        var approveRes = call("POST", GW + "/approvals/" + approvalId + "/approve",
                json("reviewComment", "Service key granted"), adminToken);
        assertStatus(200, approveRes);
        assertEquals("no-store", approveRes.headers().firstValue("Cache-Control").orElseThrow());
        var approveJson = new JsonObject(approveRes.body());
        contract.validateResponse(ops.get("approveGwApproval"), approveJson);

        String plaintextKey = approveJson.getString("issuedPlaintextKey");
        assertNotNull(plaintextKey);
        assertTrue(plaintextKey.startsWith("sk-hub-"));

        // Verify execution_result_json in DB does NOT contain plaintext key
        Row dbRow = row("SELECT execution_result_json FROM gw_approval_request WHERE id=?", approvalId);
        JsonObject exec = dbRow.getJsonObject("execution_result_json");
        assertNotNull(exec.getString("issuedKeyId"));
        assertNotNull(exec.getString("issuedKeyPrefix"));
        assertFalse(exec.encode().contains(plaintextKey), "Plaintext key must never be stored in execution_result_json");

        // GET approval also does not expose plaintext key
        var fetched = ok(200, "getGwApproval", "GET", "/approvals/" + approvalId, null, operatorAToken);
        assertFalse(fetched.encode().contains(plaintextKey));

        // Verify newly issued SERVICE key works on data-plane /v1/models (wait briefly for snapshot refresh)
        HttpResponse<String> modelsRes = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            modelsRes = call("GET", "/v1/models", null, plaintextKey);
            if (modelsRes.statusCode() == 200) break;
            Thread.sleep(100);
        }
        assertNotNull(modelsRes);
        assertStatus(200, modelsRes);
        var modelsData = new JsonObject(modelsRes.body()).getJsonArray("data");
        assertTrue(modelsData.stream().map(JsonObject.class::cast)
                .anyMatch(m -> "cat-chat-vision".equals(m.getString("id"))));
    }

    @Test @Order(5) void permissionsCancelRejectAndCrossDeptBoundaries() throws Exception {
        // 1. Operator B creates a request in deptB; Operator A cannot cancel it, Reviewer A (DEPT deptA) cannot review it
        var reqB = ok(201, "createGwApproval", "POST", "/approvals",
                json("requestType", "DEPT_BUDGET_TOP_UP", "deptId", deptB, "targetKeyId", null,
                        "payload", json("amountNanoUsd", "1000000"), "reason", "Dept B request"),
                operatorBToken);
        String idB = reqB.getString("id");

        // Cross-user get / cancel -> 403
        assertStatus(403, call("GET", GW + "/approvals/" + idB, null, operatorAToken));
        assertStatus(403, call("POST", GW + "/approvals/" + idB + "/cancel", null, operatorAToken));

        // Cross-department reviewer (deptA) cannot see or approve/reject deptB request
        assertStatus(403, call("GET", GW + "/approvals/" + idB, null, reviewerAToken));
        assertStatus(403, call("POST", GW + "/approvals/" + idB + "/approve", json(), reviewerAToken));
        assertStatus(403, call("POST", GW + "/approvals/" + idB + "/reject", json("reviewComment", "no"), reviewerAToken));
        var revPending = ok(200, "listGwApprovals", "GET", "/approvals?scope=PENDING_REVIEW", null, reviewerAToken);
        assertFalse(revPending.getJsonArray("items").stream().map(JsonObject.class::cast)
                .anyMatch(item -> idB.equals(item.getString("id"))));

        // Operator B cancels own PENDING request -> 200 CANCELED
        var canceled = ok(200, "cancelGwApproval", "POST", "/approvals/" + idB + "/cancel", null, operatorBToken);
        assertEquals("CANCELED", canceled.getString("status"));

        // Re-cancel or approve/reject after CANCELED -> 409
        assertStatus(409, call("POST", GW + "/approvals/" + idB + "/cancel", null, operatorBToken));
        assertStatus(409, call("POST", GW + "/approvals/" + idB + "/approve", json(), adminToken));
        assertStatus(409, call("POST", GW + "/approvals/" + idB + "/reject", json("reviewComment", "too late"), adminToken));

        // 2. Child department request can be reviewed (and rejected) by deptA DEPT reviewer without ledger mutation
        String childUserId = createUser("child-u", deptAChild, "OPERATOR");
        String childToken = login("child-u", password);
        long ledgerTxBefore = Long.parseLong(sqlValue("SELECT COUNT(*) FROM ledger_tx WHERE ledger_code='AI_GATEWAY'"));

        var reqChild = ok(201, "createGwApproval", "POST", "/approvals",
                json("requestType", "DEPT_BUDGET_TOP_UP", "deptId", deptAChild, "targetKeyId", null,
                        "payload", json("amountNanoUsd", "5000000"), "reason", "Child dept request"),
                childToken);
        String childApprovalId = reqChild.getString("id");

        // Operator cannot reject
        assertStatus(403, call("POST", GW + "/approvals/" + childApprovalId + "/reject",
                json("reviewComment", "nope"), operatorAToken));

        // Reviewer A (DEPT deptA) rejects child dept request -> 200 REJECTED
        var rejected = ok(200, "rejectGwApproval", "POST", "/approvals/" + childApprovalId + "/reject",
                json("reviewComment", "Insufficient justification"), reviewerAToken);
        assertEquals("REJECTED", rejected.getString("status"));
        assertEquals("Insufficient justification", rejected.getString("reviewComment"));

        long ledgerTxAfter = Long.parseLong(sqlValue("SELECT COUNT(*) FROM ledger_tx WHERE ledger_code='AI_GATEWAY'"));
        assertEquals(ledgerTxBefore, ledgerTxAfter);
        assertStatus(409, call("POST", GW + "/approvals/" + childApprovalId + "/cancel", null, childToken));
    }

    @Test @Order(6) void concurrentDoubleApproveExecutesTopUpExactlyOnce() throws Exception {
        var created = ok(201, "createGwApproval", "POST", "/approvals",
                json("requestType", "DEPT_BUDGET_TOP_UP", "deptId", deptA, "targetKeyId", null,
                        "payload", json("amountNanoUsd", "123456789"), "reason", "Concurrency race test"),
                operatorAToken);
        String approvalId = created.getString("id");
        String requestNo = created.getString("requestNo");

        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        try {
            var f1 = CompletableFuture.supplyAsync(() -> {
                ready.countDown();
                try {
                    go.await(5, TimeUnit.SECONDS);
                    return call("POST", GW + "/approvals/" + approvalId + "/approve", json("reviewComment", "c1"), adminToken);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, pool);
            var f2 = CompletableFuture.supplyAsync(() -> {
                ready.countDown();
                try {
                    go.await(5, TimeUnit.SECONDS);
                    return call("POST", GW + "/approvals/" + approvalId + "/approve", json("reviewComment", "c2"), adminToken);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, pool);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            var r1 = f1.get(15, TimeUnit.SECONDS);
            var r2 = f2.get(15, TimeUnit.SECONDS);

            List<Integer> statuses = List.of(r1.statusCode(), r2.statusCode()).stream().sorted().toList();
            assertEquals(List.of(200, 409), statuses,
                    () -> "Expected [200, 409] but got [" + r1.statusCode() + ": " + r1.body() + ", " + r2.statusCode() + ": " + r2.body() + "]");

            String txCount = sqlValue("SELECT COUNT(*) FROM ledger_tx WHERE ledger_code='AI_GATEWAY' AND memo LIKE ?",
                    "Approval " + requestNo + "%");
            assertEquals("1", txCount);
            assertTrue(await(ledger.reconciliation().reconcile("AI_GATEWAY")).balanced());
        } finally {
            pool.shutdownNow();
        }
    }

    private void createRoute(String code, String name, String routeType, boolean enabled, boolean catalogVisible,
                             String description, JsonObject capabilities, int ctxWindow, Integer maxOut,
                             JsonObject tieredPricing) throws Exception {
        var target = json("providerId", providerId, "upstreamModel", "up-" + code, "weight", 100, "priority", 10, "enabled", true);
        var body = json("modelCode", code, "displayName", name, "routeType", routeType, "pricingMode", "TOKEN",
                "defaultMaxTokens", routeType.equals("CHAT") ? 2048 : null, "enabled", enabled,
                "catalogVisible", catalogVisible, "description", description, "capabilities", capabilities,
                "contextWindow", ctxWindow, "maxOutputTokens", maxOut,
                "inputPriceNanoUsdPerMillionTokens", "1000000",
                "outputPriceNanoUsdPerMillionTokens", "2000000",
                "reasoningPriceNanoUsdPerMillionTokens", "3000000",
                "cacheReadPriceNanoUsdPerMillionTokens", "250000",
                "cacheWritePriceNanoUsdPerMillionTokens", "500000",
                "tieredPricing", tieredPricing,
                "targets", new JsonArray().add(target));
        assertStatus(201, call("POST", GW + "/routes", body, adminToken));
    }

    private JsonObject ok(int expectedStatus, String opId, String method, String path, JsonObject body, String token) throws Exception {
        var response = call(method, GW + path, body, token);
        assertStatus(expectedStatus, response);
        var decoded = Json.decodeValue(response.body());
        contract.validateResponse(ops.get(opId), decoded);
        covered.add(opId);
        return (JsonObject) decoded;
    }

    private String login(String username, String pw) throws Exception {
        var res = call("POST", API + "/auth/login", json("username", username, "password", pw), null);
        assertStatus(201, res);
        return new JsonObject(res.body()).getString("accessToken");
    }

    private String createUser(String username, String deptId, String roleCode) throws Exception {
        String userId = insert("INSERT INTO sys_user (username, nickname, dept_id, password_hash) VALUES (?, ?, ?, ?)",
                username, username, deptId, BCrypt.hashpw(password, BCrypt.gensalt(4)));
        if (roleCode != null) {
            execute("INSERT INTO sys_user_role (user_id, role_id) SELECT ?, id FROM sys_role WHERE code=?", userId, roleCode);
        }
        return userId;
    }

    private HttpResponse<String> call(String method, String path, JsonObject body, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .timeout(Duration.ofSeconds(25));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        return http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body.encode())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private long epoch() throws Exception {
        var result = await(env.redis.send(Request.cmd(Command.GET).arg(env.prefix + "gw:epoch")));
        return result == null ? 0 : result.toLong();
    }

    private String insert(String statement, Object... parameters) throws Exception {
        return Long.toString(await(env.setup.preparedQuery(statement).execute(Tuple.from(parameters)))
                .property(MySQLClient.LAST_INSERTED_ID));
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

    private static void assertStatus(int status, HttpResponse<String> response) {
        assertEquals(status, response.statusCode(),
                () -> response.request().method() + " " + response.uri() + " -> " + response.body());
    }

    private static JsonObject json(Object... fields) {
        var object = new JsonObject();
        for (int index = 0; index < fields.length; index += 2) object.put((String) fields[index], fields[index + 1]);
        return object;
    }
}
