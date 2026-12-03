package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.UserLifecycle;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.gateway.GwEpochService;
import io.adminplatform.extension.gateway.GwLedgerBridge;
import io.adminplatform.extension.gateway.UsageRecordEvent;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.adminplatform.http.Contract;
import io.ledger.core.LedgerFacade;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.mindrot.jbcrypt.BCrypt;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class GatewayFinOpsProjectsHttpTest {
    private static final String API = "/api/v1";
    private static final String GW = API + "/gw";
    private static final String MASTER_KEY = TestEnvironment.randomGatewayMasterKey();
    private static final String UPSTREAM_SECRET = "g72-secret-upstream-token";

    @TempDir static Path artifacts;
    private final Contract contract = new Contract();
    private final Map<String, Contract.Operation> ops = contract.operations().stream()
            .collect(Collectors.toMap(Contract.Operation::id, op -> op));
    private final Set<String> covered = new HashSet<>();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final String password = UUID.randomUUID().toString();
    private final Map<String, CompletableFuture<JsonObject>> usageEvents = new ConcurrentHashMap<>();
    private final List<JsonObject> mediaEvents = new java.util.concurrent.CopyOnWriteArrayList<>();

    private TestEnvironment env;
    private HttpServer mockUpstream;
    private Pool appPool;
    private LedgerFacade ledger;
    private EventBus bus;

    private String adminToken;
    private String deptA;
    private String deptAChild;
    private String deptB;
    private String deptManagerAId;
    private String deptManagerAToken;
    private String selfUserAId;
    private String selfUserAToken;
    private String selfUserBId;
    private String providerId;
    private String chatRouteId;
    private String ttsRouteId;
    private String videoRouteId;
    private boolean initialized;

    private String projAlphaId;
    private String projAlpha2Id;
    private String projArchivedId;
    private String projBetaId;

    private String keyAlphaPlaintext;
    private String keyAlphaId;
    private String keyOverridePlaintext;
    private String keyOverrideId;
    private String keyUnboundPlaintext;
    private String keyUnboundId;
    private String keyDeptBPlaintext;
    private String keyDeptBId;
    private String keySelfAPlaintext;
    private String keySelfAId;

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        execute("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");

        mockUpstream = await(env.vertx.createHttpServer().requestHandler(this::mockRequest).listen(0, "127.0.0.1"));

        var fixture = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appPool = context.getService(Pool.class).orElseThrow();
                ledger = context.getService(LedgerFacade.class).orElseThrow();
                bus = context.getService(Vertx.class).orElseThrow().eventBus();
                bus.<JsonObject>consumer(UsageRecordEvent.ADDRESS, msg -> {
                    var fut = usageEvents.get(msg.body().getString("requestId"));
                    if (fut != null) fut.complete(msg.body());
                });
                bus.<JsonObject>consumer("gw.media.job.updated", msg -> mediaEvents.add(msg.body()));
            }
        };

        var cfg = new HashMap<String, String>();
        cfg.put("APP_LEDGER_EXTENSION_ENABLED", "true");
        cfg.put("APP_AI_GATEWAY_EXTENSION_ENABLED", "true");
        cfg.put("APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER_KEY);
        cfg.put("APP_AI_GATEWAY_EXTENSION_SNAPSHOT_REFRESH_MS", "200");
        cfg.put("APP_AI_GATEWAY_EXTENSION_INGESTION_BATCH_SIZE", "1");
        cfg.put("APP_AI_GATEWAY_EXTENSION_INGESTION_FLUSH_INTERVAL_MS", "50");
        cfg.put("APP_AI_GATEWAY_EXTENSION_MEDIA_POLL_INTERVAL_MS", "200");
        cfg.put("APP_AI_GATEWAY_EXTENSION_MEDIA_STORAGE_MODE", "PROXY");
        cfg.put("HTTP_TIMEOUT_MS", "20000");
        cfg.put("MYSQL_POOL_SIZE", "1");

        env.application = await(Main.start(env.config(env.port, false, cfg),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), fixture)));

        adminToken = login("admin", env.seedPassword);
        deptA = insert("INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "FinOps-Eng", null);
        deptAChild = insert("INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "FinOps-ML", deptA);
        deptB = insert("INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "FinOps-Sales", null);

        String deptMgrRoleId = insert("INSERT INTO sys_role (code, name, data_scope) VALUES (?, ?, ?)",
                "GW_FINOPS_DEPT_MGR", "FinOps Dept Manager", "DEPT");
        execute("""
                INSERT INTO sys_role_menu (role_id, menu_id)
                SELECT ?, id FROM sys_menu WHERE permission IN (
                    'gw:project:read','gw:project:create','gw:project:update','gw:project:delete',
                    'gw:billing:read','gw:key:read','gw:key:create','gw:key:update',
                    'gw:approval:read','gw:approval:create','gw:approval:review',
                    'gw:usage-log:read','gw:media-job:read'
                )
                """, deptMgrRoleId);

        String selfRoleId = insert("INSERT INTO sys_role (code, name, data_scope) VALUES (?, ?, ?)",
                "GW_FINOPS_SELF", "FinOps Self User", "SELF");
        execute("""
                INSERT INTO sys_role_menu (role_id, menu_id)
                SELECT ?, id FROM sys_menu WHERE permission IN (
                    'gw:project:read','gw:project:create','gw:project:update','gw:project:delete',
                    'gw:billing:read','gw:key:read','gw:key:create','gw:key:update',
                    'gw:approval:read','gw:approval:create',
                    'gw:usage-log:read','gw:media-job:read'
                )
                """, selfRoleId);

        deptManagerAId = createUserWithRole("finops-mgr-a", deptA, deptMgrRoleId);
        deptManagerAToken = login("finops-mgr-a", password);

        selfUserAId = createUserWithRole("finops-self-a", deptA, selfRoleId);
        selfUserAToken = login("finops-self-a", password);

        selfUserBId = createUserWithRole("finops-self-b", deptB, selfRoleId);

        // Configure provider & routes
        var pRes = call("POST", GW + "/providers", json(
                "name", "openai-g72", "protocol", "OPENAI",
                "baseUrl", "http://127.0.0.1:" + mockUpstream.actualPort(),
                "apiKey", UPSTREAM_SECRET, "injectStreamUsage", true, "chargeOnSafetyBlock", false,
                "timeoutMs", 3000, "supportsResponsesApi", true, "defaultHeaders", new JsonObject(), "enabled", true), adminToken);
        assertStatus(201, pRes);
        providerId = new JsonObject(pRes.body()).getString("id");

        chatRouteId = createRoute("g72-chat", "G72 Chat", "CHAT", "TOKEN",
                "1000000", "2000000", "500000", "1000000");
        ttsRouteId = createRoute("g72-tts", "G72 TTS", "AUDIO_TTS", "PER_1K_CHARS",
                "15000000", "10000000", null, null);
        videoRouteId = createVideoRoute("g72-video");

        // Grant dept budgets (deptA granted via gwUpdateDeptBudget, deptB via bridge.grantDept)
        YearMonth now = YearMonth.now(ZoneOffset.UTC);
        var bridge = new GwLedgerBridge(ledger);
        await(bridge.grantDept(Long.parseLong(deptB), now, 30_000_000_000L, "g72-grant-b"));
        // Also configure dept policy so self key template permits keys and initial deptA budget is granted
        assertStatus(200, call("PUT", GW + "/budgets/dept/" + deptA, json(
                "monthlyBaseBudgetNanoUsd", "50000000000",
                "warningThresholdPct", 80,
                "selfKeyMaxMonthlyQuotaNanoUsd", "10000000000",
                "selfKeyMaxRpm", 1000,
                "selfKeyMaxTpm", 1000000,
                "selfKeyMaxConcurrentJobs", 5), adminToken));
        initialized = true;
    }

    @AfterAll void stop() throws Exception {
        try {
            if (initialized) {
                Set<String> required = Set.of(
                        "gwListProjects", "gwGetProject", "gwCreateProject", "gwUpdateProject", "gwDeleteProject",
                        "gwBillingAllocation", "gwListKeys", "gwListUsageLogs", "gwListMediaJobs", "gwGetMediaJob");
                assertTrue(covered.containsAll(required), "Missing contract validation for: " +
                        required.stream().filter(op -> !covered.contains(op)).collect(Collectors.toSet()));
            }
        } finally {
            if (mockUpstream != null) await(mockUpstream.close());
            if (env != null) env.close();
        }
    }

    @Test @Order(1) void projectCrudValidationDataScopeAndDeleteProtection() throws Exception {
        // 1. Create active projects in deptA and deptB
        var pAlpha = ok(201, "gwCreateProject", "POST", GW + "/projects", json(
                "projectCode", "proj-alpha",
                "name", "Alpha Search",
                "deptId", deptA,
                "description", "Primary search project",
                "monthlyBudgetNanoUsd", "1000000000"), deptManagerAToken);
        projAlphaId = pAlpha.getString("id");
        assertEquals("ACTIVE", pAlpha.getString("status"));
        assertEquals("FinOps-Eng", pAlpha.getString("deptName"));

        var pAlpha2 = ok(201, "gwCreateProject", "POST", GW + "/projects", json(
                "projectCode", "proj-alpha-2",
                "name", "Alpha Copilot",
                "deptId", deptA,
                "description", null,
                "monthlyBudgetNanoUsd", "0"), deptManagerAToken);
        projAlpha2Id = pAlpha2.getString("id");

        var pArchived = ok(201, "gwCreateProject", "POST", GW + "/projects", json(
                "projectCode", "proj-archived",
                "name", "Archived Project",
                "deptId", deptA,
                "monthlyBudgetNanoUsd", "500000"), adminToken);
        projArchivedId = pArchived.getString("id");

        var pBeta = ok(201, "gwCreateProject", "POST", GW + "/projects", json(
                "projectCode", "proj-beta",
                "name", "Beta CRM",
                "deptId", deptB,
                "monthlyBudgetNanoUsd", "2000000000"), adminToken);
        projBetaId = pBeta.getString("id");

        // 2. Duplicate projectCode -> 409 Conflict
        assertStatus(409, call("POST", GW + "/projects", json(
                "projectCode", "proj-alpha",
                "name", "Duplicate",
                "deptId", deptA,
                "monthlyBudgetNanoUsd", "100"), adminToken));

        // 3. Invalid projectCode / non-existent dept / disabled dept
        assertStatus(400, call("POST", GW + "/projects", json(
                "projectCode", "Invalid_Code",
                "name", "Bad",
                "deptId", deptA,
                "monthlyBudgetNanoUsd", "100"), adminToken));
        assertStatus(404, call("POST", GW + "/projects", json(
                "projectCode", "proj-missing-dept",
                "name", "No Dept",
                "deptId", "9999999",
                "monthlyBudgetNanoUsd", "100"), adminToken));

        // 4. DataScope checks on create/update/delete/list
        assertStatus(403, call("POST", GW + "/projects", json(
                "projectCode", "proj-forbid-deptb",
                "name", "Cross Dept",
                "deptId", deptB,
                "monthlyBudgetNanoUsd", "100"), deptManagerAToken));
        assertStatus(403, call("POST", GW + "/projects", json(
                "projectCode", "proj-forbid-self",
                "name", "Self Cross Dept",
                "deptId", deptB,
                "monthlyBudgetNanoUsd", "100"), selfUserAToken));
        assertStatus(403, call("PUT", GW + "/projects/" + projBetaId, json("name", "Tamper"), deptManagerAToken));
        assertStatus(403, call("DELETE", GW + "/projects/" + projBetaId, null, deptManagerAToken));

        // Dept manager can create in child dept deptAChild
        var pChild = ok(201, "gwCreateProject", "POST", GW + "/projects", json(
                "projectCode", "proj-child-ml",
                "name", "ML Child",
                "deptId", deptAChild,
                "monthlyBudgetNanoUsd", "500"), deptManagerAToken);

        // SELF user sees only own deptA (not deptB, not deptAChild)
        var selfList = ok(200, "gwListProjects", "GET", GW + "/projects?size=50", null, selfUserAToken);
        Set<String> selfCodes = codes(selfList);
        assertTrue(selfCodes.containsAll(Set.of("proj-alpha", "proj-alpha-2", "proj-archived")));
        assertFalse(selfCodes.contains("proj-beta"));
        assertFalse(selfCodes.contains("proj-child-ml"));

        // DEPT manager sees deptA + deptAChild, not deptB
        var mgrList = ok(200, "gwListProjects", "GET", GW + "/projects?size=50", null, deptManagerAToken);
        Set<String> mgrCodes = codes(mgrList);
        assertTrue(mgrCodes.containsAll(Set.of("proj-alpha", "proj-alpha-2", "proj-child-ml")));
        assertFalse(mgrCodes.contains("proj-beta"));

        assertEquals("proj-alpha", ok(200, "gwGetProject", "GET", GW + "/projects/" + projAlphaId, null, selfUserAToken)
                .getString("projectCode"));
        assertEquals("proj-child-ml", ok(200, "gwGetProject", "GET", GW + "/projects/" + pChild.getString("id"),
                null, deptManagerAToken).getString("projectCode"));
        assertStatus(404, call("GET", GW + "/projects/" + projBetaId, null, deptManagerAToken));
        assertStatus(404, call("GET", GW + "/projects/" + pChild.getString("id"), null, selfUserAToken));

        // Keyword + status + pagination filters
        var kwList = ok(200, "gwListProjects", "GET", GW + "/projects?keyword=Copilot&status=ACTIVE&page=1&size=10", null, adminToken);
        assertEquals(1L, kwList.getLong("total"));
        assertEquals("proj-alpha-2", kwList.getJsonArray("items").getJsonObject(0).getString("projectCode"));

        // 5. Update project (archive projArchivedId, reject immutable projectCode/deptId)
        var archivedRes = ok(200, "gwUpdateProject", "PUT", GW + "/projects/" + projArchivedId, json(
                "name", "Archived Project Updated",
                "status", "ARCHIVED"), adminToken);
        assertEquals("ARCHIVED", archivedRes.getString("status"));
        assertEquals("Archived Project Updated", archivedRes.getString("name"));
        assertStatus(400, call("PUT", GW + "/projects/" + projAlphaId, json(
                "name", "X", "projectCode", "proj-new"), adminToken));

        // 6. Physical delete protection across gw_virtual_key, gw_usage_log, gw_media_job, gw_alert_rule
        var tempProj = ok(201, "gwCreateProject", "POST", GW + "/projects", json(
                "projectCode", "proj-del-guard",
                "name", "Delete Guard",
                "deptId", deptA,
                "monthlyBudgetNanoUsd", "0"), adminToken);
        String tempProjId = tempProj.getString("id");

        // 6a. Referenced by gw_alert_rule -> 409
        String ruleId = insert("""
                INSERT INTO gw_alert_rule (name, rule_type, severity, enabled, dept_id, project_code)
                VALUES (?, 'PROJECT_BUDGET_RATIO', 'WARNING', 1, ?, ?)
                """, "tmp-rule", deptA, "proj-del-guard");
        assertStatus(409, call("DELETE", GW + "/projects/" + tempProjId, null, adminToken));
        execute("DELETE FROM gw_alert_rule WHERE id=?", ruleId);

        // 6b. Referenced by gw_usage_log -> 409
        String usageId = insert("""
                INSERT INTO gw_usage_log
                (request_id, virtual_key_id, owner_user_id, dept_id, project_code, route_type, inbound_protocol,
                 upstream_protocol, model_code, upstream_model, status_code, created_at)
                VALUES (?, 1, ?, ?, ?, 'CHAT', 'OPENAI', 'OPENAI', 'g72-chat', 'g72-chat', 200, UTC_TIMESTAMP(3))
                """, "del-guard-req-" + UUID.randomUUID(), deptManagerAId, deptA, "proj-del-guard");
        assertStatus(409, call("DELETE", GW + "/projects/" + tempProjId, null, adminToken));
        execute("DELETE FROM gw_usage_log WHERE id=?", usageId);

        // 6c. Referenced by gw_media_job -> 409
        String jobRowId = insert("""
                INSERT INTO gw_media_job
                (job_id, virtual_key_id, owner_user_id, dept_id, project_code, route_id, provider_id, route_type,
                 inbound_protocol, upstream_protocol, model_code, upstream_model, status, spec_json,
                 content_storage_mode, created_at, updated_at)
                VALUES (?, 1, ?, ?, ?, ?, ?, 'VIDEO', 'OPENAI', 'OPENAI', 'g72-video', 'g72-video',
                        'FAILED', '{}', 'PROXY', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                """, "mj_del_" + UUID.randomUUID().toString().replace("-", ""), deptManagerAId, deptA, "proj-del-guard",
                videoRouteId, providerId);
        assertStatus(409, call("DELETE", GW + "/projects/" + tempProjId, null, adminToken));
        execute("DELETE FROM gw_media_job WHERE id=?", jobRowId);

        // 6d. Unreferenced -> 204 Delete succeeds
        assertStatus(204, call("DELETE", GW + "/projects/" + tempProjId, null, adminToken));
        covered.add("gwDeleteProject");
        assertStatus(204, call("DELETE", GW + "/projects/" + pChild.getString("id"), null, deptManagerAToken));
    }

    @Test @Order(2) void virtualKeyBindingTransferDeptChangeAndApprovalFlow() throws Exception {
        // 1. Reject binding non-existent, ARCHIVED, or cross-dept project on create/update
        assertStatus(400, call("POST", GW + "/keys", keyCreateBody("SERVICE", deptManagerAId, deptA,
                "bad-proj-key", "proj-missing", false), adminToken));
        assertStatus(400, call("POST", GW + "/keys", keyCreateBody("SERVICE", deptManagerAId, deptA,
                "arch-proj-key", "proj-archived", false), adminToken));
        assertStatus(400, call("POST", GW + "/keys", keyCreateBody("SERVICE", deptManagerAId, deptA,
                "cross-dept-key", "proj-beta", false), adminToken));

        // 2. Create keys for test matrix
        var kAlpha = ok(201, "gwCreateKey", "POST", GW + "/keys", keyCreateBody("SERVICE", deptManagerAId, deptA,
                "svc-alpha", "proj-alpha", false), adminToken);
        keyAlphaId = kAlpha.getString("id");
        keyAlphaPlaintext = kAlpha.getString("plaintextKey");
        assertEquals("proj-alpha", kAlpha.getString("projectCode"));
        assertFalse(kAlpha.getBoolean("allowProjectOverride"));

        var kOverride = ok(201, "gwCreateKey", "POST", GW + "/keys", keyCreateBody("SERVICE", deptManagerAId, deptA,
                "svc-override", "proj-alpha", true), adminToken);
        keyOverrideId = kOverride.getString("id");
        keyOverridePlaintext = kOverride.getString("plaintextKey");
        assertEquals("proj-alpha", kOverride.getString("projectCode"));
        assertTrue(kOverride.getBoolean("allowProjectOverride"));

        var kUnbound = ok(201, "gwCreateKey", "POST", GW + "/keys", keyCreateBody("SERVICE", deptManagerAId, deptA,
                "svc-unbound", null, false), adminToken);
        keyUnboundId = kUnbound.getString("id");
        keyUnboundPlaintext = kUnbound.getString("plaintextKey");
        assertTrue(kUnbound.containsKey("projectCode"));
        assertNull(kUnbound.getString("projectCode"));
        assertFalse(kUnbound.getBoolean("allowProjectOverride"));

        var kDeptB = ok(201, "gwCreateKey", "POST", GW + "/keys", keyCreateBody("SERVICE", selfUserBId, deptB,
                "svc-beta", "proj-beta", false), adminToken);
        keyDeptBId = kDeptB.getString("id");
        keyDeptBPlaintext = kDeptB.getString("plaintextKey");

        // 3. Cannot delete proj-alpha while bound by keys -> 409
        assertStatus(409, call("DELETE", GW + "/projects/" + projAlphaId, null, adminToken));

        // 4. Filter gwListKeys by projectCode
        var listAlphaKeys = ok(200, "gwListKeys", "GET", GW + "/keys?projectCode=proj-alpha", null, adminToken);
        assertEquals(2L, listAlphaKeys.getLong("total"));

        // 5. Update key to unbind then rebind
        var tempKey = ok(201, "gwCreateKey", "POST", GW + "/keys", keyCreateBody("SERVICE", deptManagerAId, deptA,
                "svc-temp-upd", "proj-alpha", true), adminToken);
        String tempKeyId = tempKey.getString("id");
        var unboundRes = ok(200, "gwUpdateKey", "PUT", GW + "/keys/" + tempKeyId,
                keyUpdateBody("svc-temp-upd", null, false), adminToken);
        assertNull(unboundRes.getString("projectCode"));
        assertFalse(unboundRes.getBoolean("allowProjectOverride"));
        assertStatus(200, call("POST", GW + "/keys/" + tempKeyId + "/revoke", null, adminToken));
        assertStatus(204, call("DELETE", GW + "/keys/" + tempKeyId, null, adminToken));

        // 6. PERSONAL key + USER_DEPT_CHANGED clears projectCode if cross-dept
        var kPersonal = ok(201, "gwCreateKey", "POST", GW + "/keys", keyCreateBody("PERSONAL", selfUserAId, deptA,
                "self-a-key", "proj-alpha", false), selfUserAToken);
        keySelfAId = kPersonal.getString("id");
        keySelfAPlaintext = kPersonal.getString("plaintextKey");

        // Move selfUserA from deptA -> deptB via UserLifecycle event
        assertStatus(200, call("PATCH", API + "/users/" + selfUserAId, json("deptId", deptB), adminToken));
        eventually(() -> {
            Row r = row("SELECT dept_id, project_code FROM gw_virtual_key WHERE id=?", keySelfAId);
            return deptB.equals(Long.toString(r.getLong("dept_id"))) && "".equals(r.getString("project_code"));
        });
        // Move back to deptA for subsequent tests and rebind proj-alpha
        assertStatus(200, call("PATCH", API + "/users/" + selfUserAId, json("deptId", deptA), adminToken));
        eventually(() -> deptA.equals(sqlValue("SELECT dept_id FROM gw_virtual_key WHERE id=?", keySelfAId)));
        execute("UPDATE gw_virtual_key SET project_code='proj-alpha' WHERE id=?", keySelfAId);

        // 7. SERVICE_KEY_ISSUE approval preserves and applies projectCode
        assertStatus(422, call("POST", GW + "/approvals", json(
                "requestType", "SERVICE_KEY_ISSUE",
                "deptId", deptA,
                "payload", json("ownerUserId", deptManagerAId, "name", "bad-apr-key",
                        "allowedModels", new JsonArray(),
                        "rpmLimit", null, "tpmLimit", null, "maxConcurrentJobs", null,
                        "monthlyQuotaNanoUsd", null, "totalQuotaNanoUsd", null,
                        "expiresAt", null, "projectCode", "proj-beta"),
                "reason", "Cross dept project"), deptManagerAToken));

        var aprCreated = ok(201, "createGwApproval", "POST", GW + "/approvals", json(
                "requestType", "SERVICE_KEY_ISSUE",
                "deptId", deptA,
                "payload", json("ownerUserId", deptManagerAId, "name", "apr-svc-proj",
                        "allowedModels", new JsonArray(),
                        "rpmLimit", 100, "tpmLimit", 10000, "maxConcurrentJobs", 2,
                        "monthlyQuotaNanoUsd", "500000000", "totalQuotaNanoUsd", null,
                        "expiresAt", null, "projectCode", "proj-alpha-2"),
                "reason", "Issue key for Alpha Copilot"), deptManagerAToken);
        assertEquals("proj-alpha-2", aprCreated.getJsonObject("payload").getString("projectCode"));

        var aprApproved = ok(200, "approveGwApproval", "POST",
                GW + "/approvals/" + aprCreated.getString("id") + "/approve",
                json("reviewComment", "approved"), adminToken);
        String issuedKeyId = aprApproved.getJsonObject("approval")
                .getJsonObject("executionResult").getString("issuedKeyId");
        var issuedKey = ok(200, "gwGetKey", "GET", GW + "/keys/" + issuedKeyId, null, adminToken);
        assertEquals("proj-alpha-2", issuedKey.getString("projectCode"));

        // 8. Legacy PENDING approval without projectCode still approves cleanly
        String legacyReqNo = "APR-LEGACY-" + UUID.randomUUID().toString().substring(0, 8);
        String legacyAprId = insert("""
                INSERT INTO gw_approval_request
                    (request_no, request_type, status, applicant_user_id, dept_id, payload_json, reason, created_at, updated_at)
                VALUES (?, 'SERVICE_KEY_ISSUE', 'PENDING', ?, ?, ?, 'legacy', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                """, legacyReqNo, deptManagerAId, deptA,
                json("ownerUserId", deptManagerAId, "name", "legacy-svc-key", "allowedModels", new JsonArray(),
                        "rpmLimit", null, "tpmLimit", null, "maxConcurrentJobs", null,
                        "monthlyQuotaNanoUsd", null, "totalQuotaNanoUsd", null, "expiresAt", null).encode());
        var legacyApproved = ok(200, "approveGwApproval", "POST",
                GW + "/approvals/" + legacyAprId + "/approve", json("reviewComment", "ok"), adminToken);
        String legacyKeyId = legacyApproved.getJsonObject("approval")
                .getJsonObject("executionResult").getString("issuedKeyId");
        var legacyKey = ok(200, "gwGetKey", "GET", GW + "/keys/" + legacyKeyId, null, adminToken);
        assertNull(legacyKey.getString("projectCode"));

        // Trigger epoch refresh and wait for snapshot warmup
        await(env.redis.send(Request.cmd(Command.INCR).arg(env.prefix + "gw:epoch")));
        bus.publish(GwEpochService.CHANGED, new JsonObject());
        eventually(() -> getStatus("/v1/models", keyAlphaPlaintext) == 200
                && getStatus("/v1/models", keyOverridePlaintext) == 200
                && getStatus("/v1/models", keyUnboundPlaintext) == 200
                && getStatus("/v1/models", keyDeptBPlaintext) == 200
                && getStatus("/v1/models", keySelfAPlaintext) == 200);
    }

    @Test @Order(3) void dataPlaneAttributionMediaLogsSseAndMultiDimAllocation() throws Exception {
        // Subscribe to gwStreamTraffic SSE to verify projectCode on gw.usage.recorded frames
        var ticketRes = ok(201, "gwIssueMonitorTicket", "POST", GW + "/monitor/ticket", null, adminToken);
        String ticket = ticketRes.getString("ticket");
        var sseFrames = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var sseStream = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
                .sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + GW + "/monitor/stream?ticket=" + ticket))
                        .GET().build(), HttpResponse.BodyHandlers.ofLines())
                .thenAccept(resp -> resp.body().forEach(sseFrames::add));
        eventually(() -> sseFrames.stream().anyMatch(line -> line.contains("connected")));

        // 1. Chat with keyAlpha (default proj-alpha): 10 in, 20 out -> cost = 10*1000000/1e6 + 20*2000000/1e6 = 50; upstream = 10*500000/1e6 + 20*1000000/1e6 = 25
        var r1 = postDataPlane("/v1/chat/completions", keyAlphaPlaintext, chatBody("g72-chat"), null);
        assertEquals(200, r1.response().statusCode());
        assertEquals("proj-alpha", awaitUsage(r1.requestId()).getString("projectCode"));

        // 2. Chat with keyOverride + X-GW-Project: proj-alpha-2
        var r2 = postDataPlane("/v1/chat/completions", keyOverridePlaintext, chatBody("g72-chat"), "proj-alpha-2");
        assertEquals(200, r2.response().statusCode());
        assertEquals("proj-alpha-2", awaitUsage(r2.requestId()).getString("projectCode"));

        // 3. Chat with keyUnbound -> projectCode = ""
        var r3 = postDataPlane("/v1/chat/completions", keyUnboundPlaintext, chatBody("g72-chat"), null);
        assertEquals(200, r3.response().statusCode());
        assertEquals("", awaitUsage(r3.requestId()).getString("projectCode"));

        // 4. Chat with keyDeptB -> projectCode = "proj-beta"
        var r4 = postDataPlane("/v1/chat/completions", keyDeptBPlaintext, chatBody("g72-chat"), null);
        assertEquals(200, r4.response().statusCode());
        assertEquals("proj-beta", awaitUsage(r4.requestId()).getString("projectCode"));

        // 5. Chat with keySelfA -> projectCode = "proj-alpha"
        var r5 = postDataPlane("/v1/chat/completions", keySelfAPlaintext, chatBody("g72-chat"), null);
        assertEquals(200, r5.response().statusCode());
        assertEquals("proj-alpha", awaitUsage(r5.requestId()).getString("projectCode"));

        // 6. TTS with keyAlpha -> 4 chars * 15_000_000 / 1000 = 60_000; upstream = 4 * 10_000_000 / 1000 = 40_000
        var rTts = postDataPlane("/v1/audio/speech", keyAlphaPlaintext,
                new JsonObject().put("model", "g72-tts").put("input", "abcd"), null);
        assertEquals(200, rTts.response().statusCode());
        assertEquals("proj-alpha", awaitUsage(rTts.requestId()).getString("projectCode"));

        // 7. Submit async video job with keyOverride + X-GW-Project: proj-alpha-2 and wait until SUCCEEDED
        var videoSubmit = postDataPlane("/v1/videos", keyOverridePlaintext,
                new JsonObject().put("model", "g72-video").put("prompt", "ocean wave").put("seconds", 5), "proj-alpha-2");
        assertEquals(200, videoSubmit.response().statusCode());
        String jobId = new JsonObject(videoSubmit.response().body()).getString("id");
        eventually(() -> "SUCCEEDED".equals(sqlValue("SELECT status FROM gw_media_job WHERE job_id=?", jobId)));

        // Verify media events emitted with projectCode = proj-alpha-2
        assertTrue(mediaEvents.stream().anyMatch(ev ->
                jobId.equals(ev.getJsonObject("job").getString("jobId"))
                        && "proj-alpha-2".equals(ev.getJsonObject("job").getString("projectCode"))));

        // Verify SSE stream received gw.usage.recorded & gw.media-job.updated frames with projectCode
        eventually(() -> sseFrames.stream().anyMatch(l -> l.contains("\"type\":\"gw.usage.recorded\"") && l.contains("\"projectCode\":\"proj-alpha\""))
                && sseFrames.stream().anyMatch(l -> l.contains("\"type\":\"gw.media-job.updated\"") && l.contains("\"projectCode\":\"proj-alpha-2\"")));
        sseStream.cancel(true);

        // Verify gwListMediaJobs & gwGetMediaJob return projectCode
        var jobView = ok(200, "gwGetMediaJob", "GET", GW + "/media-jobs/" + jobId, null, adminToken);
        assertEquals("proj-alpha-2", jobView.getString("projectCode"));
        var jobsPage = ok(200, "gwListMediaJobs", "GET", GW + "/media-jobs?deptId=" + deptA, null, adminToken);
        assertTrue(jobsPage.getJsonArray("items").stream()
                .map(JsonObject.class::cast)
                .anyMatch(j -> jobId.equals(j.getString("jobId")) && "proj-alpha-2".equals(j.getString("projectCode"))));

        // Wait for all 6 usage logs to flush to MySQL
        eventually(() -> Long.parseLong(sqlValue(
                "SELECT COUNT(*) FROM gw_usage_log WHERE request_id IN (?,?,?,?,?,?)",
                r1.requestId(), r2.requestId(), r3.requestId(), r4.requestId(), r5.requestId(), rTts.requestId())) == 6L);

        // Verify gwListUsageLogs with projectCode filter
        var alphaLogs = ok(200, "gwListUsageLogs", "GET", GW + "/usage-logs?projectCode=proj-alpha&pageSize=20", null, adminToken);
        assertEquals(3L, alphaLogs.getLong("total"));
        for (int i = 0; i < alphaLogs.getJsonArray("items").size(); i++) {
            assertEquals("proj-alpha", alphaLogs.getJsonArray("items").getJsonObject(i).getString("projectCode"));
        }

        // Verify GwBillingAllocation across all 4 dimensions
        String month = YearMonth.now(ZoneOffset.UTC).toString();

        // 8a. groupBy=PROJECT (ALL scope)
        var byProject = ok(200, "gwBillingAllocation", "GET",
                GW + "/billing/allocation?month=" + month + "&groupBy=PROJECT", null, adminToken);
        assertAllocationReconciles(byProject, true);
        Map<String, JsonObject> projMap = indexByGroupKey(byProject.getJsonArray("items"));
        assertTrue(projMap.containsKey("proj-alpha"));
        assertTrue(projMap.containsKey("proj-alpha-2"));
        assertTrue(projMap.containsKey("proj-beta"));
        assertTrue(projMap.containsKey(""));
        assertEquals("1000000000", projMap.get("proj-alpha").getString("budgetNanoUsd"));
        assertNull(projMap.get("proj-alpha-2").getString("budgetNanoUsd"));
        assertNull(projMap.get("").getString("budgetNanoUsd"));
        assertEquals("", projMap.get("").getString("projectCode"));
        // proj-alpha-2 combines 1 chat (50) + 1 settled video job (5 * 200_000 = 1_000_000)
        assertEquals(1L, projMap.get("proj-alpha-2").getLong("requestCount"));
        assertEquals(1L, projMap.get("proj-alpha-2").getLong("mediaJobCount"));
        assertEquals("1000050", projMap.get("proj-alpha-2").getString("costNanoUsd"));
        assertEquals("500025", projMap.get("proj-alpha-2").getString("upstreamCostNanoUsd"));
        assertEquals("500025", projMap.get("proj-alpha-2").getString("marginNanoUsd"));

        // 8b. groupBy=DEPT (ALL scope)
        var byDept = ok(200, "gwBillingAllocation", "GET",
                GW + "/billing/allocation?month=" + month + "&groupBy=DEPT", null, adminToken);
        assertAllocationReconciles(byDept, true);
        assertEquals(byProject.getJsonObject("totals"), byDept.getJsonObject("totals"));
        Map<String, JsonObject> deptMap = indexByGroupKey(byDept.getJsonArray("items"));
        assertEquals("50000000000", deptMap.get(deptA).getString("budgetNanoUsd"));
        assertEquals("30000000000", deptMap.get(deptB).getString("budgetNanoUsd"));

        // 8c. groupBy=KEY (ALL scope)
        var byKey = ok(200, "gwBillingAllocation", "GET",
                GW + "/billing/allocation?month=" + month + "&groupBy=KEY", null, adminToken);
        assertAllocationReconciles(byKey, true);
        assertEquals(byProject.getJsonObject("totals"), byKey.getJsonObject("totals"));

        // 8d. groupBy=MODEL (ALL scope)
        var byModel = ok(200, "gwBillingAllocation", "GET",
                GW + "/billing/allocation?month=" + month + "&groupBy=MODEL", null, adminToken);
        assertAllocationReconciles(byModel, true);
        assertEquals(byProject.getJsonObject("totals"), byModel.getJsonObject("totals"));
        for (int i = 0; i < byModel.getJsonArray("items").size(); i++) {
            assertNull(byModel.getJsonArray("items").getJsonObject(i).getString("budgetNanoUsd"));
        }

        // 8e. Filter by deptId & projectCode
        var filtered = ok(200, "gwBillingAllocation", "GET",
                GW + "/billing/allocation?month=" + month + "&groupBy=PROJECT&deptId=" + deptA + "&projectCode=proj-alpha",
                null, adminToken);
        assertAllocationReconciles(filtered, true);
        assertEquals(1, filtered.getJsonArray("items").size());
        assertEquals("proj-alpha", filtered.getJsonArray("items").getJsonObject(0).getString("groupKey"));

        // 8f. Non-ALL scope (DEPT and SELF): upstreamCostNanoUsd & marginNanoUsd must be null
        var deptMgrAlloc = ok(200, "gwBillingAllocation", "GET",
                GW + "/billing/allocation?month=" + month + "&groupBy=DEPT", null, deptManagerAToken);
        assertAllocationReconciles(deptMgrAlloc, false);
        assertEquals(1, deptMgrAlloc.getJsonArray("items").size());
        assertEquals(deptA, deptMgrAlloc.getJsonArray("items").getJsonObject(0).getString("groupKey"));

        // Out-of-scope deptId filter returns empty items and zero totals (matching GwAnalytics)
        var outOfScope = ok(200, "gwBillingAllocation", "GET",
                GW + "/billing/allocation?month=" + month + "&groupBy=DEPT&deptId=" + deptB, null, deptManagerAToken);
        assertEquals(0, outOfScope.getJsonArray("items").size());
        assertEquals("0", outOfScope.getJsonObject("totals").getString("costNanoUsd"));
        assertNull(outOfScope.getJsonObject("totals").getValue("upstreamCostNanoUsd"));
        assertNull(outOfScope.getJsonObject("totals").getValue("marginNanoUsd"));

        // SELF user sees only selfUserA's key usage and null cost/margin
        var selfAlloc = ok(200, "gwBillingAllocation", "GET",
                GW + "/billing/allocation?month=" + month + "&groupBy=KEY", null, selfUserAToken);
        assertAllocationReconciles(selfAlloc, false);
        assertEquals(1, selfAlloc.getJsonArray("items").size());
        assertEquals(keySelfAId, selfAlloc.getJsonArray("items").getJsonObject(0).getString("groupKey"));
    }

    @Test @Order(4) void closedPoolZeroMysqlHotPathProjectResolution() throws Exception {
        // Permanently close application MySQL pool to guarantee zero SQL on the hot path
        await(appPool.close());

        // 1. Default bound projectCode without X-GW-Project -> 200, projectCode = proj-alpha
        var rDefault = postDataPlane("/v1/chat/completions", keyAlphaPlaintext, chatBody("g72-chat"), null);
        assertEquals(200, rDefault.response().statusCode());
        assertEquals("proj-alpha", awaitUsage(rDefault.requestId()).getString("projectCode"));

        // 2. allowProjectOverride=false with X-GW-Project -> 400
        var rDisallowed = postDataPlane("/v1/chat/completions", keyAlphaPlaintext, chatBody("g72-chat"), "proj-alpha-2");
        assertEquals(400, rDisallowed.response().statusCode());

        // 3. allowProjectOverride=true with case-insensitive header & ACTIVE same-dept project -> 200
        var rOverride = postDataPlaneHeader("/v1/responses", keyOverridePlaintext,
                new JsonObject().put("model", "g72-chat").put("input", "hello"), "x-gw-project", " proj-alpha-2 ");
        assertEquals(200, rOverride.response().statusCode());
        assertEquals("proj-alpha-2", awaitUsage(rOverride.requestId()).getString("projectCode"));

        // 4. Blank X-GW-Project header treated as omitted -> falls back to key's bound projectCode
        var rBlank = postDataPlane("/v1/audio/speech", keyOverridePlaintext,
                new JsonObject().put("model", "g72-tts").put("input", "hi"), "   ");
        assertEquals(200, rBlank.response().statusCode());
        assertEquals("proj-alpha", awaitUsage(rBlank.requestId()).getString("projectCode"));

        // 5. Cross-dept project header -> 400
        var rCrossDept = postDataPlane("/v1/chat/completions", keyOverridePlaintext, chatBody("g72-chat"), "proj-beta");
        assertEquals(400, rCrossDept.response().statusCode());

        // 6. ARCHIVED project header -> 400
        var rArchived = postDataPlane("/v1/chat/completions", keyOverridePlaintext, chatBody("g72-chat"), "proj-archived");
        assertEquals(400, rArchived.response().statusCode());

        // 7. Non-existent project header -> 400
        var rMissing = postDataPlane("/v1/chat/completions", keyOverridePlaintext, chatBody("g72-chat"), "no-such-project");
        assertEquals(400, rMissing.response().statusCode());
    }

    private void mockRequest(HttpServerRequest request) {
        request.bodyHandler(body -> {
            if (request.path().equals("/v1/videos")) {
                request.response().putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("id", "up_vid_" + UUID.randomUUID()).put("status", "queued").encode());
                return;
            }
            if (request.path().startsWith("/v1/videos/")) {
                String taskId = request.path().substring("/v1/videos/".length());
                request.response().putHeader("Content-Type", "application/json")
                        .end(new JsonObject()
                                .put("id", taskId)
                                .put("status", "completed")
                                .put("progress", 100)
                                .put("seconds", 5)
                                .put("url", "http://127.0.0.1:" + mockUpstream.actualPort() + "/download/" + taskId)
                                .encode());
                return;
            }
            if (request.path().equals("/v1/audio/speech")) {
                request.response().putHeader("Content-Type", "audio/mpeg")
                        .end(Buffer.buffer(new byte[]{0x49, 0x44, 0x33, 0x01}));
                return;
            }
            if (request.path().equals("/v1/responses")) {
                request.response().putHeader("Content-Type", "application/json")
                        .end(new JsonObject()
                                .put("id", "resp_g72")
                                .put("object", "response")
                                .put("status", "completed")
                                .put("output", new JsonArray().add(new JsonObject()
                                        .put("type", "message").put("role", "assistant")
                                        .put("content", new JsonArray().add(new JsonObject().put("type", "output_text").put("text", "ok")))))
                                .put("usage", new JsonObject().put("input_tokens", 10).put("output_tokens", 20).put("total_tokens", 30))
                                .encode());
                return;
            }
            request.response().putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                            .put("id", "chatcmpl-g72")
                            .put("object", "chat.completion")
                            .put("choices", new JsonArray().add(new JsonObject()
                                    .put("index", 0)
                                    .put("message", new JsonObject().put("role", "assistant").put("content", "ok"))
                                    .put("finish_reason", "stop")))
                            .put("usage", new JsonObject().put("prompt_tokens", 10).put("completion_tokens", 20).put("total_tokens", 30))
                            .encode());
        });
    }

    private void assertAllocationReconciles(JsonObject res, boolean expectAllScope) {
        JsonObject totals = res.getJsonObject("totals");
        JsonArray items = res.getJsonArray("items");
        long reqSum = 0, jobSum = 0, inSum = 0, outSum = 0, crSum = 0, cwSum = 0, rsSum = 0, audioSum = 0, charSum = 0;
        BigInteger costSum = BigInteger.ZERO;
        BigInteger upSum = BigInteger.ZERO;
        BigInteger prevCost = null;
        String prevKey = null;

        for (int i = 0; i < items.size(); i++) {
            JsonObject item = items.getJsonObject(i);
            BigInteger cost = new BigInteger(item.getString("costNanoUsd"));
            String key = item.getString("groupKey");
            if (prevCost != null) {
                int cmp = prevCost.compareTo(cost);
                assertTrue(cmp > 0 || (cmp == 0 && prevKey.compareTo(key) <= 0),
                        "Items not sorted by cost desc, groupKey asc");
            }
            prevCost = cost;
            prevKey = key;

            reqSum += item.getLong("requestCount");
            jobSum += item.getLong("mediaJobCount");
            inSum += item.getLong("inputTokens");
            outSum += item.getLong("outputTokens");
            crSum += item.getLong("cacheReadTokens");
            cwSum += item.getLong("cacheWriteTokens");
            rsSum += item.getLong("reasoningTokens");
            audioSum += item.getLong("audioDurationMs");
            charSum += item.getLong("inputCharCount");
            costSum = costSum.add(cost);

            if (expectAllScope) {
                BigInteger up = new BigInteger(item.getString("upstreamCostNanoUsd"));
                BigInteger margin = new BigInteger(item.getString("marginNanoUsd"));
                assertEquals(cost.subtract(up), margin);
                upSum = upSum.add(up);
            } else {
                assertTrue(item.containsKey("upstreamCostNanoUsd"));
                assertNull(item.getValue("upstreamCostNanoUsd"));
                assertTrue(item.containsKey("marginNanoUsd"));
                assertNull(item.getValue("marginNanoUsd"));
            }
        }

        assertEquals(reqSum, totals.getLong("requestCount"));
        assertEquals(jobSum, totals.getLong("mediaJobCount"));
        assertEquals(inSum, totals.getLong("inputTokens"));
        assertEquals(outSum, totals.getLong("outputTokens"));
        assertEquals(crSum, totals.getLong("cacheReadTokens"));
        assertEquals(cwSum, totals.getLong("cacheWriteTokens"));
        assertEquals(rsSum, totals.getLong("reasoningTokens"));
        assertEquals(audioSum, totals.getLong("audioDurationMs"));
        assertEquals(charSum, totals.getLong("inputCharCount"));
        assertEquals(costSum.toString(), totals.getString("costNanoUsd"));
        if (expectAllScope) {
            assertEquals(upSum.toString(), totals.getString("upstreamCostNanoUsd"));
            assertEquals(costSum.subtract(upSum).toString(), totals.getString("marginNanoUsd"));
        } else {
            assertTrue(totals.containsKey("upstreamCostNanoUsd"));
            assertNull(totals.getValue("upstreamCostNanoUsd"));
            assertTrue(totals.containsKey("marginNanoUsd"));
            assertNull(totals.getValue("marginNanoUsd"));
        }
    }

    private static Map<String, JsonObject> indexByGroupKey(JsonArray items) {
        Map<String, JsonObject> map = new HashMap<>();
        for (int i = 0; i < items.size(); i++) {
            JsonObject obj = items.getJsonObject(i);
            map.put(obj.getString("groupKey"), obj);
        }
        return map;
    }

    private static Set<String> codes(JsonObject page) {
        Set<String> out = new HashSet<>();
        JsonArray items = page.getJsonArray("items");
        for (int i = 0; i < items.size(); i++) {
            out.add(items.getJsonObject(i).getString("projectCode"));
        }
        return out;
    }

    private static JsonObject chatBody(String model) {
        return new JsonObject().put("model", model)
                .put("messages", new JsonArray().add(new JsonObject().put("role", "user").put("content", "hi")));
    }

    private static JsonObject keyCreateBody(String type, String ownerId, String deptId, String name,
                                            String projectCode, boolean allowOverride) {
        var obj = json("keyType", type, "ownerUserId", ownerId, "deptId", deptId, "name", name,
                "allowedModels", new JsonArray(), "rpmLimit", 100, "tpmLimit", 100000,
                "maxConcurrentJobs", 3, "monthlyQuotaNanoUsd", "5000000000",
                "totalQuotaNanoUsd", null, "expiresAt", null,
                "allowProjectOverride", allowOverride);
        if (projectCode != null) obj.put("projectCode", projectCode);
        else obj.putNull("projectCode");
        return obj;
    }

    private static JsonObject keyUpdateBody(String name, String projectCode, boolean allowOverride) {
        var obj = json("name", name, "allowedModels", new JsonArray(), "rpmLimit", 100, "tpmLimit", 100000,
                "maxConcurrentJobs", 3, "monthlyQuotaNanoUsd", "5000000000",
                "totalQuotaNanoUsd", null, "expiresAt", null,
                "allowProjectOverride", allowOverride);
        if (projectCode != null) obj.put("projectCode", projectCode);
        else obj.putNull("projectCode");
        return obj;
    }

    private String createRoute(String code, String name, String routeType, String pricingMode,
                               String inPrice, String outPrice, String upIn, String upOut) throws Exception {
        var target = json("providerId", providerId, "upstreamModel", "up-" + code,
                "weight", 100, "priority", 10, "enabled", true);
        if (upIn != null && "TOKEN".equals(pricingMode)) {
            target.put("upstreamPricingOverride", json(
                    "inputPriceNanoUsdPerMillionTokens", upIn,
                    "outputPriceNanoUsdPerMillionTokens", upOut));
        } else if ("PER_1K_CHARS".equals(pricingMode)) {
            target.put("upstreamPricingOverride", json(
                    "pricingConfigJson", json("unitPriceNanoUsd", outPrice, "specMultipliers", new JsonArray())));
        }
        boolean isToken = "TOKEN".equals(pricingMode);
        var body = json("modelCode", code, "displayName", name, "routeType", routeType, "pricingMode", pricingMode,
                "enabled", true,
                "catalogVisible", true,
                "targets", new JsonArray().add(target));
        body.put("defaultMaxTokens", "CHAT".equals(routeType) ? 2048 : null);
        if (isToken) {
            body.put("inputPriceNanoUsdPerMillionTokens", inPrice)
                    .put("outputPriceNanoUsdPerMillionTokens", outPrice)
                    .put("reasoningPriceNanoUsdPerMillionTokens", "0")
                    .put("cacheReadPriceNanoUsdPerMillionTokens", "0")
                    .put("cacheWritePriceNanoUsdPerMillionTokens", "0");
        } else {
            body.put("pricingConfigJson", json("unitPriceNanoUsd", inPrice, "specMultipliers", new JsonArray()));
        }
        var res = call("POST", GW + "/routes", body, adminToken);
        assertStatus(201, res);
        return new JsonObject(res.body()).getString("id");
    }

    private String createVideoRoute(String code) throws Exception {
        var target = json("providerId", providerId, "upstreamModel", "up-" + code,
                "weight", 100, "priority", 10, "enabled", true,
                "upstreamPricingOverride", json("pricingConfigJson",
                        json("unitPriceNanoUsd", "100000", "specMultipliers", new JsonArray())));
        var body = json("modelCode", code, "displayName", "G72 Video", "routeType", "VIDEO",
                "pricingMode", "PER_VIDEO_SECOND", "defaultMaxTokens", null, "enabled", true, "catalogVisible", true,
                "pricingConfigJson", json("unitPriceNanoUsd", "200000", "specMultipliers", new JsonArray()),
                "targets", new JsonArray().add(target));
        var res = call("POST", GW + "/routes", body, adminToken);
        assertStatus(201, res);
        return new JsonObject(res.body()).getString("id");
    }

    private record DataPlaneCall(String requestId, HttpResponse<String> response) {}

    private DataPlaneCall postDataPlane(String path, String apiKey, JsonObject body, String projectHeader) throws Exception {
        return postDataPlaneHeader(path, apiKey, body, "X-GW-Project", projectHeader);
    }

    private DataPlaneCall postDataPlaneHeader(String path, String apiKey, JsonObject body,
                                              String headerName, String headerVal) throws Exception {
        String requestId = "g72-" + UUID.randomUUID();
        usageEvents.put(requestId, new CompletableFuture<>());
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .header("X-Request-Id", requestId);
        if (headerVal != null) req.header(headerName, headerVal);
        var resp = http.send(req.POST(HttpRequest.BodyPublishers.ofString(body.encode())).build(),
                HttpResponse.BodyHandlers.ofString());
        return new DataPlaneCall(requestId, resp);
    }

    private JsonObject awaitUsage(String requestId) throws Exception {
        return usageEvents.get(requestId).get(5, TimeUnit.SECONDS);
    }

    private int getStatus(String path, String apiKey) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                        .header("Authorization", "Bearer " + apiKey).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private JsonObject ok(int expectedStatus, String opId, String method, String path, JsonObject body, String token) throws Exception {
        var response = call(method, path, body, token);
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

    private String createUserWithRole(String username, String deptId, String roleId) throws Exception {
        String userId = insert("INSERT INTO sys_user (username, nickname, dept_id, password_hash) VALUES (?, ?, ?, ?)",
                username, username, deptId, BCrypt.hashpw(password, BCrypt.gensalt(4)));
        execute("INSERT INTO sys_user_role (user_id, role_id) VALUES (?, ?)", userId, roleId);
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

    private static void eventually(CheckedCondition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Exception lastErr = null;
        while (true) {
            try {
                if (condition.ok()) return;
                lastErr = null;
            } catch (Exception err) {
                lastErr = err;
            }
            if (System.nanoTime() >= deadline) {
                if (lastErr != null) throw lastErr;
                fail("Timed out waiting for condition");
            }
            Thread.sleep(50);
        }
    }

    @FunctionalInterface private interface CheckedCondition { boolean ok() throws Exception; }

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
