package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.gateway.GatewayBillingTestAccess;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.mindrot.jbcrypt.BCrypt;

import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
final class GatewayFinOpsCsvExportHttpTest {
    private static final String API = "/api/v1";
    private static final String GW = API + "/gw";
    private static final String MASTER_KEY = TestEnvironment.randomGatewayMasterKey();
    private static final String PROMPT_CANARY = "SECRET_PROMPT_CANARY_DO_NOT_EXPORT";
    private static final String RESPONSE_CANARY = "SECRET_RESPONSE_CANARY_DO_NOT_EXPORT";

    @TempDir static Path artifacts;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final String password = UUID.randomUUID().toString();

    private TestEnvironment env;
    private Pool appPool;
    private String adminToken;
    private String deptMgrAToken;
    private String noExportToken;

    private String deptA;
    private String deptB;
    private String userMgrAId;
    private String userBId;
    private String keyEvilId;
    private String keyEvilPlaintext;
    private String keyBetaId;
    private String keyBetaPlaintext;

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        execute("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");

        var cfg = new HashMap<String, String>();
        cfg.put("APP_LEDGER_EXTENSION_ENABLED", "true");
        cfg.put("APP_AI_GATEWAY_EXTENSION_ENABLED", "true");
        cfg.put("APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER_KEY);
        cfg.put("APP_AI_GATEWAY_EXTENSION_RECONCILE_INTERVAL_MS", "0");
        cfg.put("APP_AI_GATEWAY_EXTENSION_ALERT_EVAL_INTERVAL_MS", "0");
        cfg.put("HTTP_TIMEOUT_MS", "20000");
        cfg.put("MYSQL_POOL_SIZE", "1");

        var fixture = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appPool = context.getService(Pool.class).orElseThrow();
            }
        };
        env.application = await(Main.start(env.config(env.port, false, cfg),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), fixture)));

        adminToken = login("admin", env.seedPassword);
        deptA = insert("INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "=DeptA, \"Alpha\"", null);
        deptB = insert("INSERT INTO sys_dept (name, parent_id) VALUES (?, ?)", "DeptB-Normal", null);

        String deptMgrRoleId = insert("INSERT INTO sys_role (code, name, data_scope) VALUES (?, ?, ?)",
                "GW_CSV_DEPT_MGR", "CSV Dept Manager", "DEPT");
        execute("""
                INSERT INTO sys_role_menu (role_id, menu_id)
                SELECT ?, id FROM sys_menu WHERE permission IN (
                    'gw:billing:read','gw:billing:export','gw:project:read','gw:project:create','gw:key:read','gw:key:create'
                )
                """, deptMgrRoleId);

        String noExportRoleId = insert("INSERT INTO sys_role (code, name, data_scope) VALUES (?, ?, ?)",
                "GW_CSV_NO_EXPORT", "CSV Read Only", "DEPT");
        execute("""
                INSERT INTO sys_role_menu (role_id, menu_id)
                SELECT ?, id FROM sys_menu WHERE permission IN ('gw:billing:read')
                """, noExportRoleId);

        userMgrAId = createUserWithRole("csv-mgr-a", deptA, deptMgrRoleId);
        deptMgrAToken = login("csv-mgr-a", password);

        String noExportUserId = createUserWithRole("csv-no-export", deptA, noExportRoleId);
        noExportToken = login("csv-no-export", password);

        String selfRoleId = insert("INSERT INTO sys_role (code, name, data_scope) VALUES (?, ?, ?)",
                "GW_CSV_SELF_B", "CSV Self B", "SELF");
        userBId = createUserWithRole("csv-user-b", deptB, selfRoleId);

        // Create projects including dangerous formula characters
        assertStatus(201, call("POST", GW + "/projects", json(
                "projectCode", "proj-evil",
                "name", "=HYPERLINK(\"http://evil\")",
                "deptId", deptA,
                "description", "Danger formula project",
                "monthlyBudgetNanoUsd", "5000000000"), adminToken));

        assertStatus(201, call("POST", GW + "/projects", json(
                "projectCode", "proj-beta",
                "name", "Beta Normal",
                "deptId", deptB,
                "description", "Normal project",
                "monthlyBudgetNanoUsd", "3000000000"), adminToken));

        // Create keys including dangerous formula characters in name
        var keyEvilRes = call("POST", GW + "/keys", json(
                "keyType", "SERVICE",
                "ownerUserId", userMgrAId,
                "deptId", deptA,
                "name", "+EvilKey, \"1\"",
                "projectCode", "proj-evil",
                "allowProjectOverride", false,
                "allowedModels", new JsonArray(),
                "rpmLimit", 100,
                "tpmLimit", 100000,
                "maxConcurrentJobs", 5,
                "monthlyQuotaNanoUsd", "2000000000",
                "totalQuotaNanoUsd", null,
                "expiresAt", null), adminToken);
        assertStatus(201, keyEvilRes);
        JsonObject keyEvilJson = new JsonObject(keyEvilRes.body());
        keyEvilId = keyEvilJson.getString("id");
        keyEvilPlaintext = keyEvilJson.getString("plaintextKey");

        var keyBetaRes = call("POST", GW + "/keys", json(
                "keyType", "SERVICE",
                "ownerUserId", userBId,
                "deptId", deptB,
                "name", "BetaKey",
                "projectCode", "proj-beta",
                "allowProjectOverride", false,
                "allowedModels", new JsonArray(),
                "rpmLimit", 100,
                "tpmLimit", 100000,
                "maxConcurrentJobs", 5,
                "monthlyQuotaNanoUsd", null,
                "totalQuotaNanoUsd", null,
                "expiresAt", null), adminToken);
        assertStatus(201, keyBetaRes);
        JsonObject keyBetaJson = new JsonObject(keyBetaRes.body());
        keyBetaId = keyBetaJson.getString("id");
        keyBetaPlaintext = keyBetaJson.getString("plaintextKey");

        seedBillingData();
    }

    private void seedBillingData() throws Exception {
        // 2026-11 main test month
        // Row 1 (Dept A, proj-evil, negative margin: billed=100_000_000, upstream=600_000_000 -> margin=-500_000_000)
        execute("""
                INSERT INTO gw_usage_log
                  (request_id, virtual_key_id, owner_user_id, dept_id, route_id, provider_id,
                   route_type, inbound_protocol, upstream_protocol, transcoded, model_code, upstream_model,
                   is_stream, status_code, error_code, input_tokens, output_tokens, reasoning_tokens,
                   cache_read_tokens, cache_write_tokens, usage_estimated, billed_nano_usd, upstream_cost_nano_usd,
                   ttft_ms, latency_ms, client_ip, created_at, api_surface, audio_duration_ms, input_char_count, project_code)
                VALUES
                  ('req-csv-a1', ?, ?, ?, 1, 1, 'CHAT', 'OPENAI', 'OPENAI', 0, '=cmd-model', 'gpt-4o',
                   1, 200, NULL, 1000, 500, 100, 200, 50, 0, 100000000, 600000000,
                   45, 320, '192.0.2.1', '2026-11-10 08:15:30.000', 'DEFAULT', NULL, NULL, 'proj-evil'),
                  ('req-csv-a2', ?, ?, ?, 2, 1, 'AUDIO_TTS', 'OPENAI', 'OPENAI', 0, 'tts-1', 'tts-1',
                   0, 429, 'RATE_LIMIT', 0, 0, 0, 0, 0, 0, 50000000, 10000000,
                   NULL, 120, '192.0.2.2', '2026-11-12 09:00:00.000', 'audio_speech', 4500, 320, 'proj-evil'),
                  ('req-csv-b1', ?, ?, ?, 1, 1, 'CHAT', 'ANTHROPIC', 'OPENAI', 1, 'claude-sonnet', 'gpt-4o',
                   0, 200, NULL, 2000, 800, 0, 0, 0, 0, 300000000, 100000000,
                   80, 450, '192.0.2.3', '2026-11-15 12:30:00.000', 'DEFAULT', NULL, NULL, 'proj-beta')
                """,
                keyEvilId, userMgrAId, deptA,
                keyEvilId, userMgrAId, deptA,
                keyBetaId, userBId, deptB);

        // Media jobs in 2026-11: one billed (>0) and one unbilled (=0, must be excluded from both allocation & CSV)
        execute("""
                INSERT INTO gw_media_job
                  (job_id, virtual_key_id, owner_user_id, dept_id, route_id, provider_id,
                   route_type, inbound_protocol, upstream_protocol, model_code, upstream_model,
                   status, progress_pct, spec_json, output_count, output_duration_sec,
                   estimated_cost_nano_usd, billed_nano_usd, upstream_cost_nano_usd,
                   content_storage_mode, created_at, updated_at, completed_at, project_code)
                VALUES
                  ('job-csv-a1', ?, ?, ?, 3, 1, 'VIDEO', 'OPENAI', 'OPENAI', 'sora-2', 'sora-2',
                   'SUCCEEDED', 100, ?, 1, 5, 400000000, 400000000, 250000000,
                   'PROXY', '2026-11-18 14:00:00.000', '2026-11-18 14:01:00.000', '2026-11-18 14:01:00.000', 'proj-evil'),
                  ('job-csv-unbilled', ?, ?, ?, 3, 1, 'IMAGE', 'OPENAI', 'OPENAI', 'gpt-image-1', 'gpt-image-1',
                   'FAILED', 0, ?, 0, 0, 50000000, 0, 0,
                   'PROXY', '2026-11-19 14:00:00.000', '2026-11-19 14:00:10.000', NULL, 'proj-evil')
                """,
                keyEvilId, userMgrAId, deptA, new JsonObject().put("prompt", PROMPT_CANARY).encode(),
                keyEvilId, userMgrAId, deptA, new JsonObject().put("prompt", PROMPT_CANARY).encode());

        // 2026-10 multi-batch cursor test: 550 usage_log rows (> DETAILS_BATCH_SIZE=500)
        StringBuilder batchSql = new StringBuilder("""
                INSERT INTO gw_usage_log
                  (request_id, virtual_key_id, owner_user_id, dept_id, route_id, provider_id,
                   route_type, inbound_protocol, upstream_protocol, transcoded, model_code, upstream_model,
                   is_stream, status_code, input_tokens, output_tokens, billed_nano_usd, upstream_cost_nano_usd,
                   latency_ms, created_at, api_surface, project_code)
                VALUES
                """);
        for (int i = 0; i < 550; i++) {
            if (i > 0) batchSql.append(',');
            batchSql.append(String.format(
                    "('req-batch-%04d', %s, %s, %s, 1, 1, 'CHAT', 'OPENAI', 'OPENAI', 0, 'gpt-4o-mini', 'gpt-4o-mini', 0, 200, 10, 5, 1000, 500, 15, '2026-10-15 10:00:00.000', 'DEFAULT', 'proj-evil')",
                    i, keyEvilId, userMgrAId, deptA));
        }
        await(env.setup.query(batchSql.toString()).execute());
    }

    @AfterAll void stop() throws Exception {
        if (env != null) env.close();
    }

    @Test void summaryCsvMatchesAllocationJsonWithFormulaProtectionAndDataScope() throws Exception {
        // 1. Fetch JSON allocation as admin (groupBy=PROJECT)
        var jsonResp = call("GET", GW + "/billing/allocation?month=2026-11&groupBy=PROJECT", null, adminToken);
        assertStatus(200, jsonResp);
        JsonObject allocJson = new JsonObject(jsonResp.body());
        JsonArray allocItems = allocJson.getJsonArray("items");
        JsonObject allocTotals = allocJson.getJsonObject("totals");
        assertEquals(2, allocItems.size());

        // 2. Fetch summary.csv with bom=true (default)
        var csvBomResp = callBytes("GET", GW + "/billing/export/summary.csv?month=2026-11&groupBy=PROJECT", adminToken);
        assertEquals(200, csvBomResp.statusCode());
        byte[] bomBytes = csvBomResp.body();
        assertTrue(bomBytes.length >= 3);
        assertEquals((byte) 0xEF, bomBytes[0]);
        assertEquals((byte) 0xBB, bomBytes[1]);
        assertEquals((byte) 0xBF, bomBytes[2]);

        assertTrue(csvBomResp.headers().firstValue("content-type").orElse("").startsWith("text/csv"));
        assertEquals("attachment; filename=\"gw-billing-summary-2026-11-project.csv\"",
                csvBomResp.headers().firstValue("content-disposition").orElse(""));
        assertEquals("no-store", csvBomResp.headers().firstValue("cache-control").orElse(""));
        assertEquals("nosniff", csvBomResp.headers().firstValue("x-content-type-options").orElse(""));

        String bomCsvText = new String(bomBytes, StandardCharsets.UTF_8);
        assertTrue(bomCsvText.startsWith("\uFEFF"));
        assertTrue(bomCsvText.contains("\r\n"));

        // Verify raw formula cell escaping before parsing
        assertTrue(bomCsvText.contains("\"'=HYPERLINK(\"\"http://evil\"\")\""),
                "Expected formula-escaped project name in CSV: " + bomCsvText);
        assertTrue(bomCsvText.contains("\"'=DeptA, \"\"Alpha\"\"\""),
                "Expected formula-escaped + RFC4180-quoted dept name in CSV: " + bomCsvText);

        // 3. Fetch summary.csv with bom=false and compare row-by-row against allocation JSON
        var csvNoBomResp = callBytes("GET",
                GW + "/billing/export/summary.csv?month=2026-11&groupBy=PROJECT&bom=false", adminToken);
        assertEquals(200, csvNoBomResp.statusCode());
        String noBomText = new String(csvNoBomResp.body(), StandardCharsets.UTF_8);
        assertFalse(noBomText.startsWith("\uFEFF"));

        List<List<String>> rows = parseCsv(noBomText);
        assertEquals(4, rows.size()); // header + 2 items + TOTAL
        assertEquals(List.of(
                "month", "group_by", "group_key", "group_label", "dept_id", "dept_name",
                "project_code", "project_name", "budget_nano_usd", "budget_usd",
                "request_count", "media_job_count", "input_tokens", "output_tokens",
                "cache_read_tokens", "cache_write_tokens", "reasoning_tokens",
                "audio_duration_ms", "input_char_count", "cost_nano_usd", "cost_usd",
                "upstream_cost_nano_usd", "upstream_cost_usd", "margin_nano_usd", "margin_usd"), rows.get(0));

        // Compare each allocation item row with CSV row
        for (int i = 0; i < allocItems.size(); i++) {
            JsonObject item = allocItems.getJsonObject(i);
            List<String> csvRow = rows.get(i + 1);
            assertEquals("2026-11", csvRow.get(0));
            assertEquals("PROJECT", csvRow.get(1));
            assertEquals(item.getString("groupKey"), csvRow.get(2));
            assertEquals(item.getLong("requestCount").toString(), csvRow.get(10));
            assertEquals(item.getLong("mediaJobCount").toString(), csvRow.get(11));
            assertEquals(item.getLong("inputTokens").toString(), csvRow.get(12));
            assertEquals(item.getLong("outputTokens").toString(), csvRow.get(13));
            assertEquals(item.getLong("cacheReadTokens").toString(), csvRow.get(14));
            assertEquals(item.getLong("cacheWriteTokens").toString(), csvRow.get(15));
            assertEquals(item.getLong("reasoningTokens").toString(), csvRow.get(16));
            assertEquals(item.getLong("audioDurationMs").toString(), csvRow.get(17));
            assertEquals(item.getLong("inputCharCount").toString(), csvRow.get(18));
            assertEquals(item.getString("costNanoUsd"), csvRow.get(19));
            assertEquals(item.getString("upstreamCostNanoUsd"), csvRow.get(21));
            assertEquals(item.getString("marginNanoUsd"), csvRow.get(23));
        }

        // Verify negative margin row in MODEL grouping (where req-csv-a1 is isolated with margin = -500_000_000)
        var modelCsvResp = callBytes("GET",
                GW + "/billing/export/summary.csv?month=2026-11&groupBy=MODEL&bom=false", adminToken);
        assertEquals(200, modelCsvResp.statusCode());
        String modelCsvText = new String(modelCsvResp.body(), StandardCharsets.UTF_8);
        List<List<String>> modelRows = parseCsv(modelCsvText);
        // Find '=cmd-model row; negative margin must NOT be prefixed with '
        List<String> negRow = modelRows.stream()
                .filter(r -> r.get(2).equals("'=cmd-model"))
                .findFirst().orElseThrow();
        assertEquals("-500000000", negRow.get(23));
        assertEquals("-0.500000000", negRow.get(24));

        // Verify TOTAL row matches allocation totals
        List<String> totalRow = rows.get(3);
        assertEquals("TOTAL", totalRow.get(2));
        assertEquals(allocTotals.getLong("requestCount").toString(), totalRow.get(10));
        assertEquals(allocTotals.getLong("mediaJobCount").toString(), totalRow.get(11));
        assertEquals(allocTotals.getString("costNanoUsd"), totalRow.get(19));
        assertEquals(allocTotals.getString("upstreamCostNanoUsd"), totalRow.get(21));
        assertEquals(allocTotals.getString("marginNanoUsd"), totalRow.get(23));

        // Verify KEY groupBy escapes +EvilKey
        var keyCsvResp = callBytes("GET",
                GW + "/billing/export/summary.csv?month=2026-11&groupBy=KEY&bom=false", adminToken);
        assertEquals(200, keyCsvResp.statusCode());
        String keyCsvText = new String(keyCsvResp.body(), StandardCharsets.UTF_8);
        assertTrue(keyCsvText.contains("\"'+EvilKey, \"\"1\"\"\""));

        // 4. Non-ALL scope (deptMgrAToken): only sees Dept A, upstream_cost & margin columns are blank
        var mgrResp = callBytes("GET",
                GW + "/billing/export/summary.csv?month=2026-11&groupBy=PROJECT&bom=false", deptMgrAToken);
        assertEquals(200, mgrResp.statusCode());
        List<List<String>> mgrRows = parseCsv(new String(mgrResp.body(), StandardCharsets.UTF_8));
        assertEquals(3, mgrRows.size()); // header + proj-evil + TOTAL
        assertEquals("proj-evil", mgrRows.get(1).get(2));
        for (int r = 1; r < mgrRows.size(); r++) {
            assertEquals("", mgrRows.get(r).get(21));
            assertEquals("", mgrRows.get(r).get(22));
            assertEquals("", mgrRows.get(r).get(23));
            assertEquals("", mgrRows.get(r).get(24));
        }
    }

    @Test void detailsCsvStreamsBothCursorsRespectsScopeAndRejectsInvalidParams() throws Exception {
        // 1. Month mode as admin: includes USAGE_LOG (3 rows) + MEDIA_JOB (1 billed row; excludes unbilled job)
        var monthResp = callBytes("GET",
                GW + "/billing/export/details.csv?month=2026-11&bom=false", adminToken);
        assertEquals(200, monthResp.statusCode());
        assertTrue(monthResp.headers().firstValue("content-type").orElse("").startsWith("text/csv"));
        assertEquals("attachment; filename=\"gw-billing-details-2026-11.csv\"",
                monthResp.headers().firstValue("content-disposition").orElse(""));
        assertEquals("no-store", monthResp.headers().firstValue("cache-control").orElse(""));
        assertEquals("nosniff", monthResp.headers().firstValue("x-content-type-options").orElse(""));

        String monthCsv = new String(monthResp.body(), StandardCharsets.UTF_8);
        assertFalse(monthCsv.contains(keyEvilPlaintext), "CSV must never expose plaintext virtual key");
        assertFalse(monthCsv.contains(keyBetaPlaintext), "CSV must never expose plaintext virtual key");
        assertFalse(monthCsv.contains(PROMPT_CANARY), "CSV must never expose prompt content");
        assertFalse(monthCsv.contains(RESPONSE_CANARY), "CSV must never expose response content");
        assertFalse(monthCsv.contains("job-csv-unbilled"), "Unbilled media job must not appear in details CSV");

        List<List<String>> rows = parseCsv(monthCsv);
        assertEquals(5, rows.size()); // header + 3 usage_log + 1 media_job
        assertEquals(28, rows.get(0).size());

        List<String> recordTypes = rows.subList(1, rows.size()).stream().map(r -> r.get(0)).toList();
        assertEquals(List.of("USAGE_LOG", "USAGE_LOG", "USAGE_LOG", "MEDIA_JOB"), recordTypes);

        // Verify negative margin in req-csv-a1 (unprefixed numeric) and formula-escaped model/key/project/dept
        List<String> rowA1 = rows.stream().filter(r -> r.get(1).equals("req-csv-a1")).findFirst().orElseThrow();
        assertEquals("'=DeptA, \"Alpha\"", rowA1.get(4));
        assertEquals("'=HYPERLINK(\"http://evil\")", rowA1.get(6));
        assertEquals("'+EvilKey, \"1\"", rowA1.get(8));
        assertEquals("'=cmd-model", rowA1.get(12));
        assertEquals("100000000", rowA1.get(22));
        assertEquals("0.100000000", rowA1.get(23));
        assertEquals("600000000", rowA1.get(24));
        assertEquals("0.600000000", rowA1.get(25));
        assertEquals("-500000000", rowA1.get(26));
        assertEquals("-0.500000000", rowA1.get(27));

        List<String> mediaRow = rows.get(4);
        assertEquals("MEDIA_JOB", mediaRow.get(0));
        assertEquals("job-csv-a1", mediaRow.get(1));
        assertEquals("media_async", mediaRow.get(11));
        assertEquals("SUCCEEDED", mediaRow.get(13));
        assertEquals("400000000", mediaRow.get(22));
        assertEquals("150000000", mediaRow.get(26));

        // 2. from/to mode
        var rangeResp = callBytes("GET",
                GW + "/billing/export/details.csv?from=2026-11-11T00:00:00.000Z&to=2026-11-19T00:00:00.000Z&bom=true",
                adminToken);
        assertEquals(200, rangeResp.statusCode());
        String rangeCsv = new String(rangeResp.body(), StandardCharsets.UTF_8);
        assertTrue(rangeCsv.startsWith("\uFEFF"));
        List<List<String>> rangeRows = parseCsv(rangeCsv.substring(1));
        // Includes req-csv-a2 (Nov 12), req-csv-b1 (Nov 15), job-csv-a1 (Nov 18) -> 3 data rows
        assertEquals(4, rangeRows.size());

        // 3. Non-ALL scope (deptMgrAToken): excludes deptB row, blanks upstream_cost & margin
        var mgrDetails = callBytes("GET",
                GW + "/billing/export/details.csv?month=2026-11&bom=false", deptMgrAToken);
        assertEquals(200, mgrDetails.statusCode());
        List<List<String>> mgrRows = parseCsv(new String(mgrDetails.body(), StandardCharsets.UTF_8));
        assertEquals(4, mgrRows.size()); // header + req-csv-a1 + req-csv-a2 + job-csv-a1
        assertFalse(mgrRows.stream().anyMatch(r -> r.get(1).equals("req-csv-b1")));
        for (int i = 1; i < mgrRows.size(); i++) {
            assertEquals("", mgrRows.get(i).get(24));
            assertEquals("", mgrRows.get(i).get(25));
            assertEquals("", mgrRows.get(i).get(26));
            assertEquals("", mgrRows.get(i).get(27));
        }

        // 4. Multi-batch cursor streaming (> 500 rows) with MYSQL_POOL_SIZE=1
        var multiBatchResp = callBytes("GET",
                GW + "/billing/export/details.csv?month=2026-10&bom=false", adminToken);
        assertEquals(200, multiBatchResp.statusCode());
        List<List<String>> multiRows = parseCsv(new String(multiBatchResp.body(), StandardCharsets.UTF_8));
        assertEquals(551, multiRows.size()); // header + 550 usage rows
        assertEquals("req-batch-0000", multiRows.get(1).get(1));
        assertEquals("req-batch-0549", multiRows.get(550).get(1));

        // 5. Invalid time-window parameters -> 400 standard JSON error (not empty CSV)
        assertBadRequestJson(call("GET", GW + "/billing/export/details.csv", null, adminToken));
        assertBadRequestJson(call("GET",
                GW + "/billing/export/details.csv?month=2026-11&from=2026-11-01T00:00:00.000Z&to=2026-11-02T00:00:00.000Z",
                null, adminToken));
        assertBadRequestJson(call("GET",
                GW + "/billing/export/details.csv?from=2026-11-01T00:00:00.000Z", null, adminToken));
        assertBadRequestJson(call("GET",
                GW + "/billing/export/details.csv?to=2026-11-02T00:00:00.000Z", null, adminToken));
        assertBadRequestJson(call("GET",
                GW + "/billing/export/details.csv?from=2026-11-10T00:00:00.000Z&to=2026-11-10T00:00:00.000Z",
                null, adminToken));
        assertBadRequestJson(call("GET",
                GW + "/billing/export/details.csv?from=2026-11-01T00:00:00.000Z&to=2026-12-03T00:00:00.000Z",
                null, adminToken));

        // 6. Row limit (> 50_000 default; verified via maxDetailsRows=3 on 2026-11 which has 4 rows) -> 400 JSON before CSV headers
        assertEquals(50_000L, GatewayBillingTestAccess.defaultMaxDetailsRows());
        HttpServer limitedServer = GatewayBillingTestAccess.startLimitedDetailsServer(env.vertx, appPool, 3L);
        try {
            var overLimitResp = http.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + limitedServer.actualPort() + "/limited-details.csv?month=2026-11"))
                    .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertBadRequestJson(overLimitResp);
        } finally {
            await(limitedServer.close());
        }

        // 7. Missing gw:billing:export permission -> 403
        assertStatus(403, call("GET",
                GW + "/billing/export/summary.csv?month=2026-11&groupBy=PROJECT", null, noExportToken));
        assertStatus(403, call("GET",
                GW + "/billing/export/details.csv?month=2026-11", null, noExportToken));
    }

    private static void assertBadRequestJson(HttpResponse<String> resp) {
        assertStatus(400, resp);
        assertTrue(resp.headers().firstValue("content-type").orElse("").contains("application/json"),
                "Expected application/json error body: " + resp.body());
        JsonObject err = new JsonObject(resp.body());
        assertNotNull(err.getString("errorCode"));
        assertNotNull(err.getString("message"));
    }

    private static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean inQuotes = false;
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i += 2;
                        continue;
                    }
                    inQuotes = false;
                    i++;
                    continue;
                }
                cell.append(c);
                i++;
            } else {
                if (c == '"' && cell.length() == 0) {
                    inQuotes = true;
                    i++;
                } else if (c == ',') {
                    currentRow.add(cell.toString());
                    cell.setLength(0);
                    i++;
                } else if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    currentRow.add(cell.toString());
                    cell.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                    i += 2;
                } else if (c == '\n') {
                    currentRow.add(cell.toString());
                    cell.setLength(0);
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                    i++;
                } else {
                    cell.append(c);
                    i++;
                }
            }
        }
        if (cell.length() > 0 || !currentRow.isEmpty()) {
            currentRow.add(cell.toString());
            rows.add(currentRow);
        }
        return rows;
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

    private HttpResponse<byte[]> callBytes(String method, String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path))
                .timeout(Duration.ofSeconds(25));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return http.send(request.method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    private String insert(String statement, Object... parameters) throws Exception {
        return Long.toString(await(env.setup.preparedQuery(statement).execute(Tuple.from(parameters)))
                .property(MySQLClient.LAST_INSERTED_ID));
    }

    private void execute(String statement, Object... parameters) throws Exception {
        await(env.setup.preparedQuery(statement).execute(Tuple.from(parameters)));
    }

    private static void assertStatus(int status, HttpResponse<?> response) {
        assertEquals(status, response.statusCode(),
                () -> response.request().method() + " " + response.uri() + " -> " + response.body());
    }

    private static JsonObject json(Object... fields) {
        var object = new JsonObject();
        for (int index = 0; index < fields.length; index += 2) object.put((String) fields[index], fields[index + 1]);
        return object;
    }
}
