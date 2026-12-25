package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.gateway.GwLedgerBridge;
import io.adminplatform.extension.gateway.UsageRecordEvent;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.adminplatform.http.Contract;
import io.adminplatform.app.Main;
import io.ledger.core.LedgerFacade;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.mindrot.jbcrypt.BCrypt;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class GatewayPhaseG4ATest {
    private static final String API = "/api/v1";
    private static final String GW = API + "/gw";
    private static final String MASTER_KEY = TestEnvironment.randomGatewayMasterKey();
    private static final DateTimeFormatter CYCLE = DateTimeFormatter.ofPattern("uuuuMM").withZone(ZoneOffset.UTC);

    private final Contract contract = new Contract();
    private final Map<String, Contract.Operation> contractOps = contract.operations().stream()
            .collect(java.util.stream.Collectors.toMap(Contract.Operation::id, op -> op));
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final String password = UUID.randomUUID().toString();

    @TempDir static Path artifacts;
    private TestEnvironment env;
    private Vertx appVertx;
    private LedgerFacade ledger;
    private String adminToken;
    private String deptUserToken;
    private String customUserToken;
    private String selfUserToken;

    private long dept1Id;
    private long dept2Id;
    private long selfUserId;
    private long otherUserId;
    private long key1Id;
    private long key2Id;
    private long provider1Id;
    private long provider2Id;
    private long route1Id;

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        execute("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");

        var observer = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appVertx = context.getService(Vertx.class).orElseThrow();
                ledger = context.getService(LedgerFacade.class).orElseThrow();
            }
        };

        Map<String, String> config = Map.of(
                "APP_LEDGER_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER_KEY,
                "APP_AI_GATEWAY_EXTENSION_INGESTION_BATCH_SIZE", "50",
                "APP_AI_GATEWAY_EXTENSION_INGESTION_FLUSH_INTERVAL_MS", "200",
                "HTTP_INSTANCES", "1",
                "HTTP_TIMEOUT_MS", "8000",
                "MYSQL_POOL_SIZE", "1");
        env.application = await(Main.start(env.config(env.port, false, config),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), observer)));
        adminToken = login("admin", env.seedPassword);
        seedTestTopology();
    }

    @AfterAll void stop() throws Exception {
        if (env != null) env.close();
    }

    private void seedTestTopology() throws Exception {
        dept1Id = insert("INSERT INTO sys_dept (parent_id,name,sort,enabled) VALUES (NULL,'AI-Dept-1',1,1)");
        dept2Id = insert("INSERT INTO sys_dept (parent_id,name,sort,enabled) VALUES (NULL,'AI-Dept-2',2,1)");

        String hash = BCrypt.hashpw(password, BCrypt.gensalt(4));
        selfUserId = insert("INSERT INTO sys_user (username,password_hash,nickname,dept_id,enabled) VALUES ('gw_self',?,?,?,1)", hash, "Self User", dept1Id);
        long deptUserId = insert("INSERT INTO sys_user (username,password_hash,nickname,dept_id,enabled) VALUES ('gw_dept',?,?,?,1)", hash, "Dept User", dept1Id);
        long customUserId = insert("INSERT INTO sys_user (username,password_hash,nickname,dept_id,enabled) VALUES ('gw_custom',?,?,?,1)", hash, "Custom User", dept1Id);
        otherUserId = insert("INSERT INTO sys_user (username,password_hash,nickname,dept_id,enabled) VALUES ('gw_other',?,?,?,1)", hash, "Other User", dept2Id);

        long opRoleId = queryLong("SELECT id FROM sys_role WHERE code='OPERATOR'");
        long deptRoleId = insert("INSERT INTO sys_role (code,name,data_scope) VALUES ('GW_DEPT_MGR','GW Dept Mgr','DEPT')");
        long customRoleId = insert("INSERT INTO sys_role (code,name,data_scope) VALUES ('GW_CUSTOM_MGR','GW Custom Mgr','CUSTOM')");

        for (String perm : List.of("gw:analytics:read", "gw:usage-log:read", "gw:monitor:stream", "gw:key:read")) {
            long menuId = queryLong("SELECT id FROM sys_menu WHERE permission=?", perm);
            execute("INSERT IGNORE INTO sys_role_menu (role_id,menu_id) VALUES (?,?)", deptRoleId, menuId);
            execute("INSERT IGNORE INTO sys_role_menu (role_id,menu_id) VALUES (?,?)", customRoleId, menuId);
        }
        execute("INSERT INTO sys_role_dept (role_id,dept_id) VALUES (?,?)", customRoleId, dept2Id);

        execute("INSERT INTO sys_user_role (user_id,role_id) VALUES (?,?)", selfUserId, opRoleId);
        execute("INSERT INTO sys_user_role (user_id,role_id) VALUES (?,?)", deptUserId, deptRoleId);
        execute("INSERT INTO sys_user_role (user_id,role_id) VALUES (?,?)", customUserId, customRoleId);
        execute("INSERT INTO sys_user_role (user_id,role_id) VALUES (?,?)", otherUserId, opRoleId);

        deptUserToken = login("gw_dept", password);
        customUserToken = login("gw_custom", password);
        selfUserToken = login("gw_self", password);

        provider1Id = insert("INSERT INTO gw_provider (name,protocol,base_url,api_key_ciphertext,api_key_iv,api_key_masked,default_headers_json,created_at,updated_at) VALUES ('OpenAI-Primary','OPENAI','http://127.0.0.1:9999','c','iv','sk-***',JSON_OBJECT(),UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))");
        provider2Id = insert("INSERT INTO gw_provider (name,protocol,base_url,api_key_ciphertext,api_key_iv,api_key_masked,default_headers_json,created_at,updated_at) VALUES ('Anthropic-Backup','ANTHROPIC','http://127.0.0.1:9998','c','iv','sk-***',JSON_OBJECT(),UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))");
        route1Id = insert("INSERT INTO gw_model_route (model_code,display_name,route_type,pricing_mode,created_at,updated_at) VALUES ('gpt-4o','GPT-4o','CHAT','TOKEN',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))");

        key1Id = insert("INSERT INTO gw_virtual_key (name,key_type,key_hash,key_prefix,owner_user_id,dept_id,allowed_models_json,status,created_at,updated_at) VALUES ('key-dept1','PERSONAL',?,?,?, ?,JSON_ARRAY(), 'ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))",
                "a".repeat(64), "sk-gw-1", selfUserId, dept1Id);
        key2Id = insert("INSERT INTO gw_virtual_key (name,key_type,key_hash,key_prefix,owner_user_id,dept_id,allowed_models_json,status,created_at,updated_at) VALUES ('key-dept2','PERSONAL',?,?,?, ?,JSON_ARRAY(), 'ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))",
                "b".repeat(64), "sk-gw-2", otherUserId, dept2Id);
    }

    @Test @Order(1) void ingestion500EventsAndLedgerReconciliation() throws Exception {
        Instant baseTime = Instant.now().minus(5, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MINUTES);
        BigInteger expectedTotalBilled = BigInteger.ZERO;
        BigInteger expectedTotalCost = BigInteger.ZERO;
        BigInteger expectedKey1Billed = BigInteger.ZERO;
        BigInteger expectedKey2Billed = BigInteger.ZERO;

        for (int i = 0; i < 500; i++) {
            boolean isDept1 = (i % 2 == 0);
            boolean isZeroFailed = (i % 25 == 0);
            boolean transcoded = !isDept1;
            long keyId = isDept1 ? key1Id : key2Id;
            long ownerId = isDept1 ? selfUserId : otherUserId;
            long deptId = isDept1 ? dept1Id : dept2Id;
            Long providerId = isZeroFailed ? null : (isDept1 ? provider1Id : provider2Id);
            String upstreamProto = isZeroFailed ? null : (isDept1 ? "OPENAI" : "ANTHROPIC");
            BigInteger billed = isZeroFailed ? BigInteger.ZERO : BigInteger.valueOf(1000L + i * 10L);
            BigInteger cost = isZeroFailed ? BigInteger.ZERO : BigInteger.valueOf(400L + i * 3L);

            expectedTotalBilled = expectedTotalBilled.add(billed);
            expectedTotalCost = expectedTotalCost.add(cost);
            if (isDept1) expectedKey1Billed = expectedKey1Billed.add(billed);
            else expectedKey2Billed = expectedKey2Billed.add(billed);

            var event = new UsageRecordEvent(
                    "req-g4a-" + i, keyId, ownerId, deptId, route1Id, providerId,
                    "CHAT", "OPENAI", upstreamProto, transcoded, "gpt-4o",
                    providerId == null ? null : "upstream-gpt", false,
                    isZeroFailed ? 500 : 200, isZeroFailed ? "UPSTREAM_ERROR" : null,
                    100, 50, 10, 20, 5, false, billed, cost,
                    isZeroFailed ? null : 120L, 350L, "127.0.0.1",
                    baseTime.plusMillis(i * 10L));
            var body = event.json();
            if (i == 50) body.put("diagnostics", new JsonObject().put("attempts", new JsonArray()).put("authMs", 2))
                    .put("failureStage", "UPSTREAM_HTTP").put("upstreamStatus", 503);
            appVertx.eventBus().publish(UsageRecordEvent.ADDRESS, body);
        }

        String month = CYCLE.format(baseTime);
        String expectedKey1Str = expectedKey1Billed.toString();
        waitUntil(15_000, () -> queryLong("SELECT COUNT(*) FROM gw_usage_log") == 500
                && queryLong("SELECT COUNT(*) FROM gw_usage_log WHERE (billed_nano_usd > 0 OR upstream_cost_nano_usd > 0) AND ledger_batch_id IS NULL") == 0
                && expectedKey1Str.equals(redisGet(env.prefix + "gw:spend:key:" + key1Id + ":" + month)));

        // 1. Verify MySQL counts and last_used_at
        assertEquals(500L, queryLong("SELECT COUNT(*) FROM gw_usage_log"));
        assertNotNull(queryObject("SELECT last_used_at FROM gw_virtual_key WHERE id=?", key1Id));
        assertNotNull(queryObject("SELECT last_used_at FROM gw_virtual_key WHERE id=?", key2Id));
        assertEquals(0L, queryLong("SELECT COUNT(*) FROM gw_ledger_batch WHERE status='FAILED'"));
        assertTrue(queryLong("SELECT COUNT(*) FROM gw_ledger_batch WHERE status='POSTED'") >= 2);
        assertEquals(0L, queryLong("SELECT COUNT(*) FROM gw_usage_log WHERE billed_nano_usd=0 AND upstream_cost_nano_usd=0 AND ledger_batch_id IS NOT NULL"));

        // 2. Verify Redis counters match exact SUM(billed_nano_usd)
        assertEquals(expectedKey1Billed.toString(), redisGet(env.prefix + "gw:spend:key:" + key1Id + ":" + month));
        assertEquals(expectedKey1Billed.toString(), redisGet(env.prefix + "gw:spend:key:" + key1Id + ":total"));
        assertEquals(expectedKey1Billed.toString(), redisGet(env.prefix + "gw:spend:dept:" + dept1Id + ":" + month));
        assertEquals(expectedKey2Billed.toString(), redisGet(env.prefix + "gw:spend:key:" + key2Id + ":" + month));
        assertEquals(expectedKey2Billed.toString(), redisGet(env.prefix + "gw:spend:dept:" + dept2Id + ":" + month));

        long minute = baseTime.getEpochSecond() / 60;
        assertEquals("46250", redisGet(env.prefix + "gw:rl:tpm:" + key1Id + ":" + minute));
        assertEquals("46250", redisGet(env.prefix + "gw:rl:tpm:" + key2Id + ":" + minute));

        // 3. Verify LedgerFacade.reconciliation().reconcile("AI_GATEWAY")
        var reconcile = await(ledger.reconciliation().reconcile(GwLedgerBridge.LEDGER));
        assertTrue(reconcile.balanced(), "Ledger must be balanced after 500 usage records");
        var accounts = await(ledger.accounts().listAccounts(
                new io.ledger.core.command.AccountQuery(GwLedgerBridge.LEDGER, null, null, null, null, null, null, 1, 100))).items();
        var revAcc = accounts.stream().filter(a -> "SYS:INTERNAL_REVENUE".equals(a.accountCode())).findFirst().orElseThrow();
        var cogsAcc = accounts.stream().filter(a -> "SYS:UPSTREAM_COGS".equals(a.accountCode())).findFirst().orElseThrow();
        assertEquals(expectedTotalBilled.longValueExact(), revAcc.balance());
        assertEquals(expectedTotalCost.longValueExact(), cogsAcc.balance());
    }

    @Test @Order(2) void redisRehydrationAndRetryFailedLedgerBatch() throws Exception {
        String month = YearMonth.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("uuuuMM"));
        String expectedKey1 = queryString("SELECT CAST(SUM(billed_nano_usd) AS CHAR) FROM gw_usage_log WHERE virtual_key_id=?", key1Id);

        // Delete Redis spend keys to simulate Redis restart
        await(env.redis.send(Request.cmd(Command.DEL)
                .arg(env.prefix + "gw:spend:key:" + key1Id + ":" + month)
                .arg(env.prefix + "gw:spend:key:" + key1Id + ":total")
                .arg(env.prefix + "gw:spend:dept:" + dept1Id + ":" + month)).mapEmpty());

        // GET /api/v1/gw/keys/{id} must rehydrate from gw_usage_log and return real usage
        HttpResponse<String> keyResp = call("GET", GW + "/keys/" + key1Id, null, adminToken);
        assertEquals(200, keyResp.statusCode(), keyResp.body());
        JsonObject keyJson = new JsonObject(keyResp.body());
        assertEquals(expectedKey1, keyJson.getString("currentMonthUsedNanoUsd"));
        assertEquals(expectedKey1, keyJson.getString("totalUsedNanoUsd"));
        assertEquals(expectedKey1, redisGet(env.prefix + "gw:spend:key:" + key1Id + ":" + month));

        // Test retryFailedLedgerBatches
        String failedBatchKey = "gw:usage-batch:" + month + ":" + dept1Id + ":retry-test";
        long failedBatchId = insert("INSERT INTO gw_ledger_batch (batch_key,billing_cycle,dept_id,item_count,billed_nano_usd,upstream_cost_nano_usd,ledger_tx_id,status,created_at) VALUES (?,?,?,?,?,?,NULL,'FAILED',UTC_TIMESTAMP(3))",
                failedBatchKey, YearMonth.now(ZoneOffset.UTC).toString(), dept1Id, 1, 777L, 333L);
        insert("INSERT INTO gw_usage_log (request_id,virtual_key_id,owner_user_id,dept_id,route_id,provider_id,route_type,inbound_protocol,upstream_protocol,transcoded,model_code,upstream_model,is_stream,status_code,billed_nano_usd,upstream_cost_nano_usd,latency_ms,ledger_batch_id,created_at) VALUES (?,?,?,?,?,?,?,?,?,0,'gpt-4o','gpt-4o',0,200,777,333,50,?,UTC_TIMESTAMP(3))",
                "req-retry-test-1", key1Id, selfUserId, dept1Id, route1Id, provider1Id, "CHAT", "OPENAI", "OPENAI", failedBatchId);

        int retried = await(new GwLedgerBridge(ledger).retryFailedLedgerBatches(env.setup));
        assertEquals(1, retried);
        assertEquals("POSTED", queryString("SELECT status FROM gw_ledger_batch WHERE id=?", failedBatchId));
        assertTrue(await(ledger.reconciliation().reconcile(GwLedgerBridge.LEDGER)).balanced());
    }

    @Test @Order(3) void analyticsAndUsageLogsDataScopeIsolation() throws Exception {
        String from = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS).toString();
        String to = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MILLIS).toString();

        // Overview: ALL vs DEPT vs CUSTOM vs SELF
        JsonObject allOverview = getJson("gwGetAnalyticsOverview", GW + "/analytics/overview?from=" + from + "&to=" + to, adminToken);
        assertTrue(allOverview.containsKey("upstreamCostNanoUsd"));
        assertEquals(501, allOverview.getInteger("requestCount"));
        assertEquals(20.0 / 125, allOverview.getDouble("cacheHitRate"));
        JsonObject emptyOverview = getJson("gwGetAnalyticsOverview",
                GW + "/analytics/overview?from=" + Instant.parse(from).minus(2, ChronoUnit.HOURS) + "&to=" + from,
                adminToken);
        assertEquals(0.0, emptyOverview.getDouble("cacheHitRate"));

        JsonObject deptOverview = getJson("gwGetAnalyticsOverview", GW + "/analytics/overview?from=" + from + "&to=" + to, deptUserToken);
        assertFalse(deptOverview.containsKey("upstreamCostNanoUsd"));
        assertEquals(251, deptOverview.getInteger("requestCount"));

        JsonObject customOverview = getJson("gwGetAnalyticsOverview", GW + "/analytics/overview?from=" + from + "&to=" + to, customUserToken);
        assertFalse(customOverview.containsKey("upstreamCostNanoUsd"));
        assertEquals(250, customOverview.getInteger("requestCount"));

        JsonObject selfOverview = getJson("gwGetAnalyticsOverview", GW + "/analytics/overview?from=" + from + "&to=" + to, selfUserToken);
        assertFalse(selfOverview.containsKey("upstreamCostNanoUsd"));
        assertEquals(251, selfOverview.getInteger("requestCount"));

        // Timeseries (HOUR & DAY)
        JsonObject tsHour = getJson("gwGetAnalyticsTimeseries", GW + "/analytics/timeseries?from=" + from + "&to=" + to + "&interval=HOUR", deptUserToken);
        assertFalse(tsHour.getJsonArray("items").isEmpty());
        assertFalse(tsHour.getJsonArray("items").getJsonObject(0).containsKey("upstreamCostNanoUsd"));

        // Breakdown across dimensions
        for (String dim : List.of("model", "provider", "routeType", "inboundProtocol", "upstreamProtocol", "dept", "key")) {
            JsonObject bd = getJson("gwGetAnalyticsBreakdown", GW + "/analytics/breakdown?from=" + from + "&to=" + to + "&groupBy=" + dim, adminToken);
            assertFalse(bd.getJsonArray("items").isEmpty(), "Breakdown empty for " + dim);
            assertTrue(bd.getJsonArray("items").getJsonObject(0).containsKey("upstreamCostNanoUsd"));
        }

        String failed = GW + "/usage-logs?failedOnly=true&requestId=req-g4a-50";
        var detail = getJson("gwListUsageLogs", failed, adminToken).getJsonArray("items").getJsonObject(0);
        assertEquals(503, detail.getInteger("upstreamStatus"));
        assertEquals(2, detail.getJsonObject("diagnostics").getInteger("authMs"));
        assertFalse(getJson("gwListUsageLogs", failed, selfUserToken).getJsonArray("items").getJsonObject(0).containsKey("diagnostics"));
        assertEquals(0, getJson("gwListUsageLogs", GW + "/usage-logs?failedOnly=true&requestId=req-g4a-52", adminToken).getInteger("total"));

        // Usage logs pagination & filters
        JsonObject logsAll = getJson("gwListUsageLogs", GW + "/usage-logs?page=1&pageSize=10&transcoded=true", adminToken);
        assertEquals(250L, logsAll.getLong("total"));
        assertTrue(logsAll.getJsonArray("items").getJsonObject(0).containsKey("upstreamCostNanoUsd"));

        JsonObject logsSelf = getJson("gwListUsageLogs", GW + "/usage-logs?page=1&pageSize=10", selfUserToken);
        assertEquals(251L, logsSelf.getLong("total"));
        assertFalse(logsSelf.getJsonArray("items").getJsonObject(0).containsKey("upstreamCostNanoUsd"));
    }

    @Test @Order(4) void sseMonitorTicketAndDataScopeStream() throws Exception {
        // 1. Issue tickets for ALL and SELF
        HttpResponse<String> adminTicketResp = call("POST", GW + "/monitor/ticket", "{}", adminToken);
        assertEquals(201, adminTicketResp.statusCode(), adminTicketResp.body());
        assertEquals("no-store", adminTicketResp.headers().firstValue("Cache-Control").orElse(""));
        String adminTicket = new JsonObject(adminTicketResp.body()).getString("ticket");

        HttpResponse<String> selfTicketResp = call("POST", GW + "/monitor/ticket", "{}", selfUserToken);
        assertEquals(201, selfTicketResp.statusCode());
        String selfTicket = new JsonObject(selfTicketResp.body()).getString("ticket");

        // 2. Open two SSE streams
        List<JsonObject> adminEvents = new CopyOnWriteArrayList<>();
        List<JsonObject> selfEvents = new CopyOnWriteArrayList<>();
        var adminStream = openSse(adminTicket, adminEvents);
        var selfStream = openSse(selfTicket, selfEvents);

        try {
            waitUntil(5_000, () -> adminStream.connected && selfStream.connected);

            // Reusing the same ticket must return 401
            HttpResponse<String> reuseResp = call("GET", GW + "/monitor/stream?ticket=" + adminTicket, null, null);
            assertEquals(401, reuseResp.statusCode());

            // Publish one event for selfUser/dept1 and one for otherUser/dept2
            var ev1 = new UsageRecordEvent("req-sse-1", key1Id, selfUserId, dept1Id, route1Id, provider1Id,
                    "CHAT", "OPENAI", "OPENAI", false, "gpt-4o", "gpt-4o", false, 200, null,
                    10, 20, 0, 0, 0, false, BigInteger.valueOf(111), BigInteger.valueOf(55),
                    30L, 100L, "127.0.0.1", Instant.now());
            var ev2 = new UsageRecordEvent("req-sse-2", key2Id, otherUserId, dept2Id, route1Id, provider2Id,
                    "CHAT", "OPENAI", "ANTHROPIC", true, "gpt-4o", "claude", false, 200, null,
                    10, 20, 0, 0, 0, false, BigInteger.valueOf(222), BigInteger.valueOf(66),
                    40L, 120L, "127.0.0.1", Instant.now());
            appVertx.eventBus().publish(UsageRecordEvent.ADDRESS, ev1.json());
            appVertx.eventBus().publish(UsageRecordEvent.ADDRESS, ev2.json());

            waitUntil(5_000, () -> adminEvents.size() >= 2 && selfEvents.size() >= 1);
            assertEquals(2, adminEvents.size());
            assertTrue(adminEvents.get(0).getJsonObject("data").containsKey("upstreamCostNanoUsd"));

            // SELF must only see ev1 and must NOT see upstreamCostNanoUsd
            Thread.sleep(200);
            assertEquals(1, selfEvents.size());
            assertEquals("req-sse-1", selfEvents.get(0).getString("id"));
            assertFalse(selfEvents.get(0).getJsonObject("data").containsKey("upstreamCostNanoUsd"));
        } finally {
            adminStream.close();
            selfStream.close();
        }
        // Flush any events from SSE test so shutdown is clean
        waitUntil(5_000, () -> queryLong("SELECT COUNT(*) FROM gw_usage_log WHERE request_id IN ('req-sse-1','req-sse-2')") == 2);
    }

    @Test @Order(5) void gracefulShutdownFlushesRemainingQueue() throws Exception {
        // Send 3 events (below batchSize=50), then immediately stop application; all 3 must flush to MySQL
        for (int i = 0; i < 3; i++) {
            var ev = new UsageRecordEvent("req-shutdown-" + i, key1Id, selfUserId, dept1Id, route1Id, provider1Id,
                    "CHAT", "OPENAI", "OPENAI", false, "gpt-4o", "gpt-4o", false, 200, null,
                    10, 10, 0, 0, 0, false, BigInteger.valueOf(50), BigInteger.valueOf(20),
                    20L, 50L, "127.0.0.1", Instant.now());
            appVertx.eventBus().publish(UsageRecordEvent.ADDRESS, ev.json());
        }
        Thread.sleep(50);
        await(env.application.close());
        env.application = null;
        assertEquals(3L, queryLong("SELECT COUNT(*) FROM gw_usage_log WHERE request_id LIKE 'req-shutdown-%'"));
        assertTrue(await(new LedgerFacade(env.setup).reconciliation().reconcile(GwLedgerBridge.LEDGER)).balanced());
    }

    private SseHandle openSse(String ticket, List<JsonObject> sink) throws Exception {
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
                        if (line.startsWith(": connected")) handle.connected = true;
                        else if (line.startsWith("data: ")) {
                            sink.add(new JsonObject(line.substring(6)));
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
        volatile java.io.InputStream stream;
        @Override public void close() {
            if (stream != null) try { stream.close(); } catch (Exception ignored) {}
        }
    }

    private JsonObject getJson(String opId, String path, String token) throws Exception {
        HttpResponse<String> resp = call("GET", path, null, token);
        assertEquals(200, resp.statusCode(), opId + ": " + resp.body());
        JsonObject json = new JsonObject(resp.body());
        contract.validateResponse(contractOps.get(opId), json);
        return json;
    }

    private HttpResponse<String> call(String method, String path, String body, String token) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .timeout(Duration.ofSeconds(5));
        if (token != null) req.header("Authorization", "Bearer " + token);
        if (body != null) req.header("Content-Type", "application/json");
        HttpRequest.BodyPublisher publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        return http.send(req.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString());
    }

    private String login(String username, String pwd) throws Exception {
        HttpResponse<String> resp = call("POST", API + "/auth/login",
                new JsonObject().put("username", username).put("password", pwd).encode(), null);
        assertEquals(201, resp.statusCode(), resp.body());
        return new JsonObject(resp.body()).getString("accessToken");
    }

    private String redisGet(String key) throws Exception {
        var resp = await(env.redis.send(Request.cmd(Command.GET).arg(key)));
        return resp == null ? null : resp.toString();
    }

    private long insert(String sql, Object... args) throws Exception {
        return await(env.setup.preparedQuery(sql).execute(Tuple.from(args))
                .compose(ignored -> env.setup.query("SELECT LAST_INSERT_ID() AS id").execute())
                .map(rows -> rows.iterator().next().getLong("id")));
    }

    private void execute(String sql, Object... args) throws Exception {
        await(env.setup.preparedQuery(sql).execute(Tuple.from(args)).mapEmpty());
    }

    private long queryLong(String sql, Object... args) throws Exception {
        return await(env.setup.preparedQuery(sql).execute(Tuple.from(args))
                .map(rows -> ((Number) rows.iterator().next().getValue(0)).longValue()));
    }

    private String queryString(String sql, Object... args) throws Exception {
        return await(env.setup.preparedQuery(sql).execute(Tuple.from(args))
                .map(rows -> rows.iterator().next().getString(0)));
    }

    private Object queryObject(String sql, Object... args) throws Exception {
        return await(env.setup.preparedQuery(sql).execute(Tuple.from(args))
                .map(rows -> rows.iterator().next().getValue(0)));
    }

    @FunctionalInterface
    interface Check { boolean ok() throws Exception; }

    private static void waitUntil(long timeoutMs, Check check) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (check.ok()) return;
            Thread.sleep(50);
        }
        assertTrue(check.ok(), "Condition not met within " + timeoutMs + "ms");
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
