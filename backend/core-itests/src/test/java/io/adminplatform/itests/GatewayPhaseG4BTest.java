package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.gateway.GwLedgerBridge;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.ledger.core.LedgerFacade;
import io.ledger.core.model.HoldStatus;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
final class GatewayPhaseG4BTest {
    private static final String API = "/api/v1";
    private static final String GW = API + "/gw";
    private static final String CPA_TASK_ID = "8ffcd0d5-18da-462f-9eb4-c95b6f57cdda";
    private static final String MASTER_KEY = TestEnvironment.randomGatewayMasterKey();
    private static final DateTimeFormatter CYCLE = DateTimeFormatter.ofPattern("uuuuMM").withZone(ZoneOffset.UTC);

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final String password = UUID.randomUUID().toString();

    @TempDir static Path artifacts;
    private TestEnvironment env;
    private Vertx appVertx;
    private LedgerFacade ledger;
    private HttpServer mockOpenAi;
    private HttpServer mockGemini;
    private int openAiPort;
    private int geminiPort;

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
    private long zeroConcKeyId;
    private String key1Plain;
    private String key2Plain;
    private String zeroConcKeyPlain;
    private long openAiProviderId;
    private long geminiProviderId;
    private long safetyChargeProviderId;
    private long videoRouteId;
    private long failoverRouteId;
    private long safetyChargeRouteId;

    // Mock upstream state
    private final AtomicReference<String> openAiPollPhase = new AtomicReference<>("QUEUED");
    private final AtomicInteger openAiActualSeconds = new AtomicInteger(6);
    private final AtomicReference<String> openAiSubmitMode = new AtomicReference<>("OK");
    private final AtomicReference<String> openAiVideoSize = new AtomicReference<>();
    private final AtomicReference<String> geminiPollPhase = new AtomicReference<>("RUNNING");
    private final byte[] expectedVideoBytes = "MOCK_MP4_BINARY_PAYLOAD_1234567890".getBytes(StandardCharsets.UTF_8);

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        execute("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");

        startMockUpstreams();

        var observer = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appVertx = context.getService(Vertx.class).orElseThrow();
                ledger = context.getService(LedgerFacade.class).orElseThrow();
            }
        };

        Path cacheDir = artifacts.resolve("media-cache");
        Map<String, String> config = Map.of(
                "APP_LEDGER_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER_KEY,
                "APP_AI_GATEWAY_EXTENSION_MEDIA_CACHE_DIR", cacheDir.toString(),
                "APP_AI_GATEWAY_EXTENSION_MEDIA_POLL_INTERVAL_MS", "300",
                "APP_AI_GATEWAY_EXTENSION_SNAPSHOT_REFRESH_MS", "200",
                "HTTP_INSTANCES", "1",
                "HTTP_TIMEOUT_MS", "8000",
                "MYSQL_POOL_SIZE", "1");
        env.application = await(Main.start(env.config(env.port, false, config),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), observer)));
        adminToken = login("admin", env.seedPassword);
        seedTopology();
    }

    @AfterAll void stop() throws Exception {
        try {
            var closes = new java.util.ArrayList<Future<Void>>();
            if (mockOpenAi != null) closes.add(mockOpenAi.close());
            if (mockGemini != null) closes.add(mockGemini.close());
            await(Future.join(closes));
        } finally {
            if (env != null) env.close();
        }
    }

    private void startMockUpstreams() throws Exception {
        Vertx v = env.vertx;
        mockOpenAi = await(v.createHttpServer().requestHandler(req -> req.bodyHandler(body -> {
            String path = req.path();
            if ("POST".equals(req.method().name()) && "/v1/videos".equals(path)) {
                openAiVideoSize.set(body.toJsonObject().getString("size"));
                String mode = openAiSubmitMode.get();
                if ("503".equals(mode)) {
                    req.response().setStatusCode(503).end(new JsonObject().put("error", "overloaded").encode());
                    return;
                }
                if ("CPA".equals(mode)) {
                    req.response().putHeader("Content-Type", "application/json")
                            .end(new JsonObject().put("request_id", CPA_TASK_ID).encode());
                    return;
                }
                req.response().setStatusCode(200).putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("id", "oa_task_" + UUID.randomUUID().toString().substring(0, 8))
                                .put("status", "queued").put("progress", 0).encode());
                return;
            }
            if ("GET".equals(req.method().name()) && path.startsWith("/v1/videos/") && path.endsWith("/content")) {
                req.response().setStatusCode(200).putHeader("Content-Type", "video/mp4")
                        .end(io.vertx.core.buffer.Buffer.buffer(expectedVideoBytes));
                return;
            }
            if ("GET".equals(req.method().name()) && path.startsWith("/v1/videos/")) {
                if (path.equals("/v1/videos/" + CPA_TASK_ID)) {
                    var video = new JsonObject().put("url", "http://127.0.0.1:" + geminiPort + "/files/cpa.mp4")
                            .put("duration", 5);
                    req.response().putHeader("Content-Type", "application/json")
                            .end(new JsonObject().put("status", "done").put("progress", 100).put("video", video).encode());
                    return;
                }
                String phase = openAiPollPhase.get();
                JsonObject resp = switch (phase) {
                    case "RUNNING" -> new JsonObject().put("id", "oa_task").put("status", "in_progress").put("progress", 50);
                    case "SUCCEEDED" -> new JsonObject().put("id", "oa_task").put("status", "completed").put("progress", 100)
                            .put("seconds", String.valueOf(openAiActualSeconds.get()));
                    case "SAFETY_BLOCK" -> new JsonObject().put("id", "oa_task").put("status", "failed")
                            .put("error", new JsonObject().put("code", "content_policy_violation").put("message", "NSFW safety block"));
                    case "UPSTREAM_ERROR" -> new JsonObject().put("id", "oa_task").put("status", "failed")
                            .put("error", new JsonObject().put("code", "server_error").put("message", "Render node crashed"));
                    default -> new JsonObject().put("id", "oa_task").put("status", "queued").put("progress", 0);
                };
                req.response().setStatusCode(200).putHeader("Content-Type", "application/json").end(resp.encode());
                return;
            }
            if ("POST".equals(req.method().name()) && path.endsWith("/cancel")) {
                req.response().setStatusCode(200).end(new JsonObject().put("status", "cancelled").encode());
                return;
            }
            req.response().setStatusCode(404).end();
        })).listen(0, "127.0.0.1"));
        openAiPort = mockOpenAi.actualPort();

        mockGemini = await(v.createHttpServer().requestHandler(req -> req.bodyHandler(body -> {
            String path = req.path();
            if ("POST".equals(req.method().name()) && path.endsWith(":predictLongRunning")) {
                assertNotNull(req.getHeader("x-goog-api-key"), "Gemini upstream must receive x-goog-api-key");
                req.response().setStatusCode(200).putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("name", "models/veo-2/operations/gm_" + UUID.randomUUID().toString().substring(0, 8))
                                .put("done", false).encode());
                return;
            }
            if ("GET".equals(req.method().name()) && path.startsWith("/v1beta/models/") && path.contains("/operations/")) {
                String phase = geminiPollPhase.get();
                JsonObject resp = switch (phase) {
                    case "SUCCEEDED" -> new JsonObject().put("name", path.substring(8)).put("done", true)
                            .put("metadata", new JsonObject().put("progressPercentage", 100))
                            .put("response", new JsonObject()
                                    .put("durationSeconds", 5)
                                    .put("generatedVideos", new JsonArray().add(new JsonObject()
                                            .put("video", new JsonObject().put("uri", "http://127.0.0.1:" + geminiPort + "/files/out.mp4")))));
                    case "SAFETY_BLOCK" -> new JsonObject().put("name", path.substring(8)).put("done", true)
                            .put("error", new JsonObject().put("code", 400).put("status", "RAI_MEDIA_FILTERED")
                                    .put("message", "Blocked by safety filter"));
                    default -> new JsonObject().put("name", path.substring(8)).put("done", false)
                            .put("metadata", new JsonObject().put("state", "RUNNING").put("progressPercentage", 40));
                };
                req.response().setStatusCode(200).putHeader("Content-Type", "application/json").end(resp.encode());
                return;
            }
            if ("GET".equals(req.method().name()) && "/files/out.mp4".equals(path)) {
                req.response().setStatusCode(200).putHeader("Content-Type", "video/mp4")
                        .end(io.vertx.core.buffer.Buffer.buffer(expectedVideoBytes));
                return;
            }
            if ("GET".equals(req.method().name()) && "/files/cpa.mp4".equals(path)) {
                if (req.getHeader("Authorization") != null) {
                    req.response().setStatusCode(403).end();
                    return;
                }
                req.response().putHeader("Content-Type", "video/mp4")
                        .end(io.vertx.core.buffer.Buffer.buffer(expectedVideoBytes));
                return;
            }
            req.response().setStatusCode(404).end();
        })).listen(0, "127.0.0.1"));
        geminiPort = mockGemini.actualPort();
    }

    private void seedTopology() throws Exception {
        dept1Id = insert("INSERT INTO sys_dept (name,parent_id,sort,enabled) VALUES ('MediaDept1',NULL,1,1)");
        dept2Id = insert("INSERT INTO sys_dept (name,parent_id,sort,enabled) VALUES ('MediaDept2',NULL,2,1)");
        String hash = BCrypt.hashpw(password, BCrypt.gensalt(4));
        long deptUserId = insert("INSERT INTO sys_user (username,password_hash,nickname,dept_id,enabled) VALUES ('g4b_dept',?,'DeptUser',?,1)", hash, dept1Id);
        long customUserId = insert("INSERT INTO sys_user (username,password_hash,nickname,dept_id,enabled) VALUES ('g4b_custom',?,'CustomUser',?,1)", hash, dept2Id);
        selfUserId = insert("INSERT INTO sys_user (username,password_hash,nickname,dept_id,enabled) VALUES ('g4b_self',?,'SelfUser',?,1)", hash, dept1Id);
        otherUserId = insert("INSERT INTO sys_user (username,password_hash,nickname,dept_id,enabled) VALUES ('g4b_other',?,'OtherUser',?,1)", hash, dept2Id);

        long deptRole = insert("INSERT INTO sys_role (code,name,data_scope) VALUES ('g4b_dept_role','DeptRole','DEPT')");
        long customRole = insert("INSERT INTO sys_role (code,name,data_scope) VALUES ('g4b_custom_role','CustomRole','CUSTOM')");
        long selfRole = insert("INSERT INTO sys_role (code,name,data_scope) VALUES ('g4b_self_role','SelfRole','SELF')");

        for (long rid : List.of(deptRole, customRole, selfRole)) {
            execute("INSERT INTO sys_role_menu (role_id,menu_id) SELECT ?, id FROM sys_menu WHERE permission IN ('gw:media-job:read','gw:media-job:cancel','gw:monitor:stream')", rid);
        }
        execute("INSERT INTO sys_role_dept (role_id,dept_id) VALUES (?,?)", customRole, dept2Id);
        execute("INSERT INTO sys_user_role (user_id,role_id) VALUES (?,?),(?,?),(?,?)",
                deptUserId, deptRole, customUserId, customRole, selfUserId, selfRole);

        deptUserToken = login("g4b_dept", password);
        customUserToken = login("g4b_custom", password);
        selfUserToken = login("g4b_self", password);

        // Grant $100 monthly budget to dept1 and dept2 via API
        for (long did : List.of(dept1Id, dept2Id)) {
            HttpResponse<String> put = apiRequest("PUT", GW + "/budgets/dept/" + did, adminToken,
                    new JsonObject().put("monthlyBaseBudgetNanoUsd", "100000000000").put("warningThresholdPct", 80)
                            .put("selfKeyMaxMonthlyQuotaNanoUsd", "100").put("selfKeyMaxRpm", 10)
                            .put("selfKeyMaxTpm", 500).put("selfKeyMaxConcurrentJobs", 1));
            assertEquals(200, put.statusCode(), put.body());
        }

        // Providers via API
        openAiProviderId = createProvider("oa-video", "OPENAI", "http://127.0.0.1:" + openAiPort, false);
        geminiProviderId = createProvider("gm-veo", "GEMINI", "http://127.0.0.1:" + geminiPort, false);
        safetyChargeProviderId = createProvider("gm-safety-charge", "GEMINI", "http://127.0.0.1:" + geminiPort, true);

        // Routes:
        // 1. sora-2: $0.20/sec (10s = $2.00 hold), upstream $0.10/sec
        JsonObject pricing = new JsonObject().put("unitPriceNanoUsd", "200000000").put("specMultipliers", new JsonArray());
        JsonObject upOverride = new JsonObject().put("pricingConfigJson",
                new JsonObject().put("unitPriceNanoUsd", "100000000").put("specMultipliers", new JsonArray()));
        videoRouteId = createRoute("sora-2", "VIDEO", "PER_VIDEO_SECOND", pricing,
                new JsonArray().add(new JsonObject().put("providerId", Long.toString(openAiProviderId))
                        .put("upstreamModel", "sora-2").put("priority", 10).put("weight", 100).put("enabled", true)
                        .put("upstreamPricingOverride", upOverride)));

        // 2. failover-veo: primary OpenAI (priority 10), backup Gemini (priority 20)
        failoverRouteId = createRoute("failover-veo", "VIDEO", "PER_VIDEO_SECOND", pricing,
                new JsonArray()
                        .add(new JsonObject().put("providerId", Long.toString(openAiProviderId))
                                .put("upstreamModel", "sora-primary").put("priority", 10).put("weight", 100).put("enabled", true))
                        .add(new JsonObject().put("providerId", Long.toString(geminiProviderId))
                                .put("upstreamModel", "veo-2").put("priority", 20).put("weight", 100).put("enabled", true)));

        // 3. safety-charge-veo: Gemini with charge_on_safety_block=true
        safetyChargeRouteId = createRoute("safety-charge-veo", "VIDEO", "PER_VIDEO_SECOND", pricing,
                new JsonArray().add(new JsonObject().put("providerId", Long.toString(safetyChargeProviderId))
                        .put("upstreamModel", "veo-2").put("priority", 10).put("weight", 100).put("enabled", true)));

        // Keys: key1 (dept1, selfUser, maxConcurrentJobs=1), key2 (dept2, otherUser, maxConcurrentJobs=2), zeroConcKey (maxConcurrentJobs=0)
        var k1 = createKey("key1", dept1Id, selfUserId, 1);
        key1Id = k1.id();
        key1Plain = k1.plain();
        var k2 = createKey("key2", dept2Id, otherUserId, 2);
        key2Id = k2.id();
        key2Plain = k2.plain();
        var k0 = createKey("key0", dept1Id, selfUserId, 0);
        zeroConcKeyId = k0.id();
        zeroConcKeyPlain = k0.plain();

        // Wait for snapshot to pick up new routes/keys
        Thread.sleep(400);
    }

    @Test @Order(1) void normalVideoCompletionPartialSettlementAndReconciliation() throws Exception {
        // Open SSE stream for admin to verify gw.media-job.updated events
        List<String> sseEvents = new CopyOnWriteArrayList<>();
        HttpResponse<String> ticketRes = apiRequest("POST", GW + "/monitor/ticket", adminToken, new JsonObject());
        assertEquals(201, ticketRes.statusCode());
        String ticket = new JsonObject(ticketRes.body()).getString("ticket");

        Thread sseThread = new Thread(() -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + GW + "/monitor/stream?ticket=" + ticket))
                        .GET().build();
                HttpResponse<java.io.InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                try (var reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("data:")) sseEvents.add(line.substring(5).trim());
                    }
                }
            } catch (Exception ignored) {}
        });
        sseThread.setDaemon(true);
        sseThread.start();
        Thread.sleep(200);

        openAiSubmitMode.set("OK");
        openAiPollPhase.set("QUEUED");
        openAiActualSeconds.set(6); // 6s * $0.20 = $1.20 billed vs $2.00 hold

        HttpResponse<String> submit = dataPlanePost("/v1/videos", key1Plain,
                new JsonObject().put("model", "sora-2").put("prompt", "TOP_SECRET_PROMPT_DO_NOT_LOG")
                        .put("seconds", "10").put("size", "720p"));
        assertEquals(200, submit.statusCode(), submit.body());
        assertEquals("1280x720", openAiVideoSize.get());
        String jobId = new JsonObject(submit.body()).getString("id");
        assertNotNull(jobId);

        // Check hold is OPEN & frozen in Redis is 2_000_000_000 & active slot is 1
        Row jobRow = queryOne("SELECT * FROM gw_media_job WHERE job_id = ?", jobId);
        assertEquals(2_000_000_000L, jobRow.getLong("estimated_cost_nano_usd"));
        assertFalse(jobRow.getJsonObject("spec_json").encode().contains("TOP_SECRET_PROMPT_DO_NOT_LOG"));
        long holdId = jobRow.getLong("ledger_hold_id");
        var hold = await(ledger.holds().getHold(GwLedgerBridge.LEDGER, holdId));
        assertEquals(HoldStatus.OPEN, hold.status());

        String cycle = CYCLE.format(java.time.Instant.now());
        assertEquals("2000000000", redisGet(env.prefix + "gw:frozen:dept:" + dept1Id + ":" + cycle));
        assertEquals("1", redisGet(env.prefix + "gw:jobs:active:" + key1Id));

        // Advance mock upstream to RUNNING(50%) then SUCCEEDED(6s)
        openAiPollPhase.set("RUNNING");
        waitForStatus(jobId, "RUNNING");
        openAiPollPhase.set("SUCCEEDED");
        waitForStatus(jobId, "SUCCEEDED");

        // Verify partial settlement ($1.20 billed, $0.80 released, $0.60 COGS)
        Row doneRow = queryOne("SELECT * FROM gw_media_job WHERE job_id = ?", jobId);
        assertEquals(1_200_000_000L, doneRow.getLong("billed_nano_usd"));
        assertEquals(600_000_000L, doneRow.getLong("upstream_cost_nano_usd"));
        var settledHold = await(ledger.holds().getHold(GwLedgerBridge.LEDGER, holdId));
        assertEquals(HoldStatus.SETTLED, settledHold.status());
        assertEquals(1_200_000_000L, settledHold.settledAmount());

        assertEquals("0", redisGet(env.prefix + "gw:frozen:dept:" + dept1Id + ":" + cycle));
        assertEquals("0", redisGet(env.prefix + "gw:jobs:active:" + key1Id));
        assertEquals("1200000000", redisGet(env.prefix + "gw:spend:key:" + key1Id + ":" + cycle));
        assertEquals("1200000000", redisGet(env.prefix + "gw:spend:dept:" + dept1Id + ":" + cycle));

        var reconcile = await(ledger.reconciliation().reconcile(GwLedgerBridge.LEDGER));
        assertTrue(reconcile.balanced(), "Ledger must be balanced after partial settlement");

        // Verify LOCAL_CACHE content download & cross-user 403
        HttpResponse<byte[]> dl = dataPlaneGetBytes("/v1/media/" + jobId + "/content", key1Plain);
        assertEquals(200, dl.statusCode());
        assertArrayEquals(expectedVideoBytes, dl.body());

        HttpResponse<byte[]> forbiddenDl = dataPlaneGetBytes("/v1/media/" + jobId + "/content", key2Plain);
        assertEquals(403, forbiddenDl.statusCode());

        // Verify SSE received gw.media-job.updated events
        assertTrue(sseEvents.stream().anyMatch(e -> e.contains(jobId) && e.contains("SUCCEEDED")),
                "SSE should receive gw.media-job.updated for " + jobId);
    }

    @Test @Order(2) void crossProtocolSubmitFailoverBothDirections() throws Exception {
        // 1. OpenAI inbound -> primary OpenAI 503 -> failover to Gemini Veo
        openAiSubmitMode.set("503");
        geminiPollPhase.set("SUCCEEDED");
        HttpResponse<String> oaToGm = dataPlanePost("/v1/videos", key1Plain,
                new JsonObject().put("model", "failover-veo").put("prompt", "cross failover").put("seconds", "5"));
        assertEquals(200, oaToGm.statusCode(), oaToGm.body());
        String jobId1 = new JsonObject(oaToGm.body()).getString("id");
        waitForStatus(jobId1, "SUCCEEDED");
        Row r1 = queryOne("SELECT * FROM gw_media_job WHERE job_id = ?", jobId1);
        assertEquals("OPENAI", r1.getString("inbound_protocol"));
        assertEquals("GEMINI", r1.getString("upstream_protocol"));

        // 2. Gemini inbound -> OpenAI upstream
        openAiSubmitMode.set("OK");
        openAiPollPhase.set("SUCCEEDED");
        openAiActualSeconds.set(5);
        HttpResponse<String> gmToOa = dataPlanePostGemini("/v1beta/models/sora-2:predictLongRunning", key1Plain,
                new JsonObject().put("instances", new JsonArray().add(new JsonObject().put("prompt", "gemini to openai")))
                        .put("parameters", new JsonObject().put("durationSeconds", 5)));
        assertEquals(200, gmToOa.statusCode(), gmToOa.body());
        String opName = new JsonObject(gmToOa.body()).getString("name");
        assertTrue(opName.startsWith("operations/"));
        String jobId2 = opName.substring("operations/".length());
        waitForStatus(jobId2, "SUCCEEDED");
        HttpResponse<String> gmStatus = dataPlaneGetGemini("/v1beta/operations/" + jobId2, key1Plain);
        assertEquals(200, gmStatus.statusCode());
        assertTrue(new JsonObject(gmStatus.body()).getBoolean("done"));
    }

    @Test @Order(3) void failureRefundVsChargeOnSafetyBlock() throws Exception {
        // 1. UPSTREAM_ERROR -> voidHold (full refund)
        openAiSubmitMode.set("OK");
        openAiPollPhase.set("UPSTREAM_ERROR");
        HttpResponse<String> errSubmit = dataPlanePost("/v1/videos", key1Plain,
                new JsonObject().put("model", "sora-2").put("prompt", "fail test").put("seconds", "5"));
        assertEquals(200, errSubmit.statusCode());
        String errJobId = new JsonObject(errSubmit.body()).getString("id");
        waitForStatus(errJobId, "FAILED");
        Row errRow = queryOne("SELECT * FROM gw_media_job WHERE job_id = ?", errJobId);
        assertEquals("UPSTREAM_ERROR", errRow.getString("failure_category"));
        assertEquals(0L, errRow.getLong("billed_nano_usd"));
        assertEquals(HoldStatus.VOIDED, await(ledger.holds().getHold(GwLedgerBridge.LEDGER, errRow.getLong("ledger_hold_id"))).status());

        // 2. SAFETY_BLOCK with charge_on_safety_block=0 -> voidHold
        openAiPollPhase.set("SAFETY_BLOCK");
        HttpResponse<String> sbFree = dataPlanePost("/v1/videos", key1Plain,
                new JsonObject().put("model", "sora-2").put("prompt", "safety free").put("seconds", "5"));
        assertEquals(200, sbFree.statusCode());
        String sbFreeId = new JsonObject(sbFree.body()).getString("id");
        waitForStatus(sbFreeId, "FAILED");
        Row sbFreeRow = queryOne("SELECT * FROM gw_media_job WHERE job_id = ?", sbFreeId);
        assertEquals("SAFETY_BLOCK", sbFreeRow.getString("failure_category"));
        assertEquals(0L, sbFreeRow.getLong("billed_nano_usd"));
        assertEquals(HoldStatus.VOIDED, await(ledger.holds().getHold(GwLedgerBridge.LEDGER, sbFreeRow.getLong("ledger_hold_id"))).status());

        // 3. SAFETY_BLOCK with charge_on_safety_block=1 -> settleHold
        geminiPollPhase.set("SAFETY_BLOCK");
        HttpResponse<String> sbCharge = dataPlanePost("/v1/videos", key1Plain,
                new JsonObject().put("model", "safety-charge-veo").put("prompt", "safety charge").put("seconds", "5"));
        assertEquals(200, sbCharge.statusCode());
        String sbChargeId = new JsonObject(sbCharge.body()).getString("id");
        waitForStatus(sbChargeId, "FAILED");
        Row sbChargeRow = queryOne("SELECT * FROM gw_media_job WHERE job_id = ?", sbChargeId);
        assertEquals("SAFETY_BLOCK", sbChargeRow.getString("failure_category"));
        assertEquals(1_000_000_000L, sbChargeRow.getLong("billed_nano_usd"));
        assertEquals(HoldStatus.SETTLED, await(ledger.holds().getHold(GwLedgerBridge.LEDGER, sbChargeRow.getLong("ledger_hold_id"))).status());
        assertTrue(await(ledger.reconciliation().reconcile(GwLedgerBridge.LEDGER)).balanced());
    }

    @Test @Order(4) void concurrencyLimitAndControlPlaneCancel() throws Exception {
        // key0 has max_concurrent_jobs = 0 -> immediate 429
        HttpResponse<String> zeroRes = dataPlanePost("/v1/videos", zeroConcKeyPlain,
                new JsonObject().put("model", "sora-2").put("prompt", "blocked").put("seconds", "5"));
        assertEquals(429, zeroRes.statusCode(), zeroRes.body());

        // key1 has max_concurrent_jobs = 1 -> first succeeds, second 429, then cancel frees slot
        openAiSubmitMode.set("OK");
        openAiPollPhase.set("QUEUED");
        HttpResponse<String> first = dataPlanePost("/v1/videos", key1Plain,
                new JsonObject().put("model", "sora-2").put("prompt", "slot 1").put("seconds", "5"));
        assertEquals(200, first.statusCode());
        String jobId = new JsonObject(first.body()).getString("id");

        HttpResponse<String> second = dataPlanePost("/v1/videos", key1Plain,
                new JsonObject().put("model", "sora-2").put("prompt", "slot 2").put("seconds", "5"));
        assertEquals(429, second.statusCode(), second.body());

        // Cancel via control plane
        HttpResponse<String> cancelRes = apiRequest("POST", GW + "/media-jobs/" + jobId + "/cancel", selfUserToken, new JsonObject());
        assertEquals(200, cancelRes.statusCode(), cancelRes.body());
        assertEquals("CANCELED", new JsonObject(cancelRes.body()).getString("status"));

        // Re-canceling returns 200 CANCELED (idempotent per OpenAPI)
        HttpResponse<String> cancelAgain = apiRequest("POST", GW + "/media-jobs/" + jobId + "/cancel", selfUserToken, new JsonObject());
        assertEquals(200, cancelAgain.statusCode());

        // Slot is now free
        assertEquals("0", redisGet(env.prefix + "gw:jobs:active:" + key1Id));
        openAiPollPhase.set("SUCCEEDED");
        HttpResponse<String> third = dataPlanePost("/v1/videos", key1Plain,
                new JsonObject().put("model", "sora-2").put("prompt", "slot freed").put("seconds", "5"));
        assertEquals(200, third.statusCode());
        String jobId3 = new JsonObject(third.body()).getString("id");
        waitForStatus(jobId3, "SUCCEEDED");

        // Canceling terminal job returns 409
        HttpResponse<String> cancelTerminal = apiRequest("POST", GW + "/media-jobs/" + jobId3 + "/cancel", selfUserToken, new JsonObject());
        assertEquals(409, cancelTerminal.statusCode());
    }

    @Test @Order(5) void controlPlaneDataScopeAndExpiredCacheCleanup() throws Exception {
        // Submit a job for key2 (dept2, otherUser)
        openAiSubmitMode.set("OK");
        openAiPollPhase.set("SUCCEEDED");
        HttpResponse<String> k2Submit = dataPlanePost("/v1/videos", key2Plain,
                new JsonObject().put("model", "sora-2").put("prompt", "dept2 job").put("seconds", "5"));
        assertEquals(200, k2Submit.statusCode());
        String dept2JobId = new JsonObject(k2Submit.body()).getString("id");
        waitForStatus(dept2JobId, "SUCCEEDED");

        // ADMIN (ALL) sees upstreamCostNanoUsd and both depts
        HttpResponse<String> adminList = apiRequest("GET", GW + "/media-jobs?page=1&pageSize=20", adminToken, null);
        assertEquals(200, adminList.statusCode());
        JsonArray adminItems = new JsonObject(adminList.body()).getJsonArray("items");
        assertFalse(adminItems.isEmpty());
        assertTrue(adminItems.getJsonObject(0).containsKey("upstreamCostNanoUsd"));

        // SELF user (selfUserId, dept1) does NOT see dept2JobId and does NOT see upstreamCostNanoUsd
        HttpResponse<String> selfList = apiRequest("GET", GW + "/media-jobs?page=1&pageSize=50", selfUserToken, null);
        assertEquals(200, selfList.statusCode());
        JsonArray selfItems = new JsonObject(selfList.body()).getJsonArray("items");
        assertFalse(selfItems.isEmpty());
        assertFalse(selfItems.getJsonObject(0).containsKey("upstreamCostNanoUsd"));
        assertEquals(403, apiRequest("GET", GW + "/media-jobs/" + dept2JobId, selfUserToken, null).statusCode());

        // CUSTOM user (dept2) sees dept2JobId without upstreamCostNanoUsd
        HttpResponse<String> customGet = apiRequest("GET", GW + "/media-jobs/" + dept2JobId, customUserToken, null);
        assertEquals(200, customGet.statusCode());
        assertFalse(new JsonObject(customGet.body()).containsKey("upstreamCostNanoUsd"));

        // DEPT user (dept1) cannot see dept2JobId
        assertEquals(403, apiRequest("GET", GW + "/media-jobs/" + dept2JobId, deptUserToken, null).statusCode());

        // Expired cache cleanup: set content_expires_at in the past and wait for poller tick
        Row beforeCleanup = queryOne("SELECT content_path FROM gw_media_job WHERE job_id = ?", dept2JobId);
        String relPath = beforeCleanup.getString("content_path");
        assertNotNull(relPath);
        Path diskFile = artifacts.resolve("media-cache").resolve(relPath);
        assertTrue(Files.exists(diskFile));

        execute("UPDATE gw_media_job SET content_expires_at = DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 1 MINUTE) WHERE job_id = ?", dept2JobId);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Row afterCleanup = queryOne("SELECT content_path FROM gw_media_job WHERE job_id = ?", dept2JobId);
        while (System.nanoTime() < deadline && (Files.exists(diskFile) || afterCleanup.getString("content_path") != null)) {
            Thread.sleep(150);
            afterCleanup = queryOne("SELECT content_path FROM gw_media_job WHERE job_id = ?", dept2JobId);
        }
        assertFalse(Files.exists(diskFile), "Expired cache file must be deleted from disk");
        assertNull(afterCleanup.getString("content_path"));
    }

    @Test @Order(6) void proxyModeStreamsWithoutDiskWriteOrKeyExposure() throws Exception {
        openAiSubmitMode.set("OK");
        openAiPollPhase.set("SUCCEEDED");
        HttpResponse<String> submit = dataPlanePost("/v1/videos", key2Plain,
                new JsonObject().put("model", "sora-2").put("prompt", "proxy test").put("seconds", "5"));
        assertEquals(200, submit.statusCode());
        String jobId = new JsonObject(submit.body()).getString("id");
        waitForStatus(jobId, "SUCCEEDED");

        // Switch job to PROXY mode and remove local file to verify pure streaming proxy
        Row r = queryOne("SELECT content_path FROM gw_media_job WHERE job_id = ?", jobId);
        if (r.getString("content_path") != null) {
            Files.deleteIfExists(artifacts.resolve("media-cache").resolve(r.getString("content_path")));
        }
        execute("UPDATE gw_media_job SET content_storage_mode='PROXY', content_path=NULL WHERE job_id = ?", jobId);

        long filesBefore = Files.list(artifacts.resolve("media-cache")).count();
        HttpResponse<byte[]> proxyRes = dataPlaneGetBytes("/v1/media/" + jobId + "/content", key2Plain);
        assertEquals(200, proxyRes.statusCode());
        assertArrayEquals(expectedVideoBytes, proxyRes.body());
        assertNull(proxyRes.headers().firstValue("x-goog-api-key").orElse(null));
        long filesAfter = Files.list(artifacts.resolve("media-cache")).count();
        assertEquals(filesBefore, filesAfter, "PROXY mode must not write files to disk");
    }

    @Test @Order(7) void cpaRequestIdAndCompletedVideoAreDownloadable() throws Exception {
        openAiSubmitMode.set("CPA");
        try {
            HttpResponse<String> submit = dataPlanePost("/v1/videos", key1Plain,
                    new JsonObject().put("model", "sora-2").put("prompt", "Quiet lake").put("size", "720p"));
            assertEquals(200, submit.statusCode(), submit.body());
            assertEquals("1280x720", openAiVideoSize.get());
            String jobId = new JsonObject(submit.body()).getString("id");
            waitForStatus(jobId, "SUCCEEDED");
            Row job = queryOne("SELECT upstream_task_id, output_duration_sec FROM gw_media_job WHERE job_id = ?", jobId);
            assertEquals(CPA_TASK_ID, job.getString("upstream_task_id"));
            assertEquals(5, job.getInteger("output_duration_sec"));
            HttpResponse<byte[]> download = dataPlaneGetBytes("/v1/media/" + jobId + "/content", key1Plain);
            assertEquals(200, download.statusCode());
            assertArrayEquals(expectedVideoBytes, download.body());
        } finally {
            openAiSubmitMode.set("OK");
        }
    }

    private void waitForStatus(String jobId, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            Row row = queryOne("SELECT status FROM gw_media_job WHERE job_id = ?", jobId);
            if (row != null && expected.equals(row.getString("status"))) return;
            Thread.sleep(100);
        }
        Row actual = queryOne("SELECT status, error_message FROM gw_media_job WHERE job_id = ?", jobId);
        fail("Timed out waiting for job " + jobId + " to reach " + expected + ", actual: "
                + (actual == null ? "null" : actual.getString("status") + " / " + actual.getString("error_message")));
    }

    private long createProvider(String name, String protocol, String baseUrl, boolean chargeOnSafetyBlock) throws Exception {
        HttpResponse<String> res = apiRequest("POST", GW + "/providers", adminToken, new JsonObject()
                .put("name", name).put("protocol", protocol).put("baseUrl", baseUrl)
                .put("apiKey", "upstream-secret-key").put("defaultHeaders", new JsonObject())
                .put("injectStreamUsage", true).put("chargeOnSafetyBlock", chargeOnSafetyBlock)
                .put("timeoutMs", 5000).put("enabled", true));
        assertEquals(201, res.statusCode(), res.body());
        return Long.parseLong(new JsonObject(res.body()).getString("id"));
    }

    private long createRoute(String modelCode, String routeType, String pricingMode,
                             JsonObject pricingConfig, JsonArray targets) throws Exception {
        HttpResponse<String> res = apiRequest("POST", GW + "/routes", adminToken, new JsonObject()
                .put("modelCode", modelCode).put("displayName", modelCode)
                .put("routeType", routeType).put("pricingMode", pricingMode)
                .putNull("defaultMaxTokens")
                .put("pricingConfigJson", pricingConfig).put("enabled", true).put("targets", targets));
        assertEquals(201, res.statusCode(), res.body());
        return Long.parseLong(new JsonObject(res.body()).getString("id"));
    }

    private record CreatedKey(long id, String plain) {}

    private CreatedKey createKey(String name, long deptId, long ownerUserId, int maxConcurrentJobs) throws Exception {
        HttpResponse<String> res = apiRequest("POST", GW + "/keys", adminToken, new JsonObject()
                .put("name", name).put("keyType", "PERSONAL").put("ownerUserId", Long.toString(ownerUserId))
                .put("deptId", Long.toString(deptId)).put("allowedModels", new JsonArray())
                .putNull("expiresAt").putNull("monthlyQuotaNanoUsd").putNull("totalQuotaNanoUsd")
                .put("rpmLimit", 1000).putNull("tpmLimit").put("maxConcurrentJobs", maxConcurrentJobs));
        assertEquals(201, res.statusCode(), res.body());
        JsonObject body = new JsonObject(res.body());
        return new CreatedKey(Long.parseLong(body.getString("id")), body.getString("plaintextKey"));
    }

    private String login(String username, String pwd) throws Exception {
        HttpResponse<String> res = apiRequest("POST", API + "/auth/login", null,
                new JsonObject().put("username", username).put("password", pwd));
        assertEquals(201, res.statusCode(), res.body());
        return new JsonObject(res.body()).getString("accessToken");
    }

    private HttpResponse<String> apiRequest(String method, String path, String token, JsonObject body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .timeout(Duration.ofSeconds(8));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (body != null) {
            b.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body.encode()));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> dataPlanePost(String path, String vkey, JsonObject body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .timeout(Duration.ofSeconds(8))
                .header("Authorization", "Bearer " + vkey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.encode())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> dataPlanePostGemini(String path, String vkey, JsonObject body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .timeout(Duration.ofSeconds(8))
                .header("x-goog-api-key", vkey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.encode())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> dataPlaneGetGemini(String path, String vkey) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .timeout(Duration.ofSeconds(8))
                .header("x-goog-api-key", vkey)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<byte[]> dataPlaneGetBytes(String path, String vkey) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .timeout(Duration.ofSeconds(8))
                .header("Authorization", "Bearer " + vkey)
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private String redisGet(String key) throws Exception {
        var resp = await(env.redis.send(Request.cmd(Command.GET).arg(key)));
        return resp == null ? null : resp.toString();
    }

    private Row queryOne(String sql, Object... params) throws Exception {
        var rows = await(env.setup.preparedQuery(sql).execute(Tuple.from(params)));
        return rows.iterator().hasNext() ? rows.iterator().next() : null;
    }

    private long insert(String sql, Object... params) throws Exception {
        var rows = await(env.setup.preparedQuery(sql).execute(Tuple.from(params)));
        return rows.property(io.vertx.mysqlclient.MySQLClient.LAST_INSERTED_ID);
    }

    private void execute(String sql, Object... params) throws Exception {
        await(env.setup.preparedQuery(sql).execute(Tuple.from(params)));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }
}
