package io.adminplatform.itests;

import io.adminplatform.app.Main;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.adminplatform.http.Contract;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.SAME_THREAD)
final class LedgerPeriodAndHoldHttpTest {
    static final Set<String> OPERATIONS = Set.of("listLedgerPeriods", "closeLedgerPeriod", "getLedgerTrialBalance",
            "exportLedgerTrialBalanceCsv", "expireOverdueLedgerHolds");
    private static final String ROOT = "/api/v1/ledger";
    private static final String LEDGER = "period-ledger";
    private static final String HISTORY = "period-history";
    private static final String CLOSE = ROOT + "/periods/close";
    private static final String TRIAL = ROOT + "/trial-balance";
    private static final String EXPIRE = ROOT + "/holds/expire-overdue";
    private static final String TRANSACTIONS = ROOT + "/transactions";
    private static final String AMOUNT = "9000000000000000000";
    private final Contract contract = new Contract();
    private final Map<String, Contract.Operation> ledgerOperations = contract.operations().stream()
            .filter(op -> op.extension() && op.path().startsWith(ROOT + "/"))
            .collect(Collectors.toMap(Contract.Operation::id, op -> op));
    private final Set<String> covered = new HashSet<>();
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private TestEnvironment env;
    private String admin;

    @Test void closesPeriodsStreamsExactBalancesAndExpiresHolds(@TempDir Path artifacts) throws Exception {
        TestEnvironment.requireServices();
        try (var environment = new TestEnvironment(artifacts)) {
            env = environment;
            assertTrue(env.sqlVersion().startsWith("8.4."));
            env.provision();
            await(env.setup.query("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'").execute());
            await(env.setup.query("""
                    INSERT INTO sys_user (username,nickname,password_hash)
                    SELECT 'period-viewer','Period viewer',password_hash FROM sys_user WHERE username='admin'
                    """).execute());
            start("3600000");
            String viewer = login("period-viewer");
            LocalDate today = LocalDate.parse(env.sqlString("SELECT UTC_DATE()"));
            LocalDate yesterday = today.minusDays(1);
            String from = today + "T00:00:00.000Z";

            String debit = account(LEDGER, "wallet", "=1+1", "ASSET");
            String credit = account(LEDGER, "source", "Opening source", "EQUITY");
            String beginning = post(LEDGER, debit, credit, "70", "opening").getString("id");
            backdate(beginning, yesterday);
            String first = post(LEDGER, debit, credit, AMOUNT, "first").getString("id");
            expect(201, call("POST", reversePath(first), reversal("first-reversal"), admin));
            String last = post(LEDGER, debit, credit, AMOUNT, "last").getString("id");
            createRule();

            var live = checked("getLedgerTrialBalance", TRIAL + "?ledgerCode=" + LEDGER + "&from=" + from, null);
            assertEquals("LIVE", live.getString("source"));
            assertNull(live.getValue("period"));
            assertTrue(live.getBoolean("balanced"));
            assertItem(live, debit, "70", "18000000000000000000", AMOUNT, "9000000000000000070");
            assertItem(live, credit, "70", AMOUNT, "18000000000000000000", "9000000000000000070");
            var total = live.getJsonArray("assetTotals").getJsonObject(0);
            assertTrue(total.getBoolean("balanced"));
            for (String side : List.of("Debit", "Credit")) {
                assertEquals("70", total.getString("opening" + side + "Normal"));
                assertEquals("9000000000000000070", total.getString("closing" + side + "Normal"));
            }
            assertEquals("27000000000000000000", total.getString("periodDebit"));
            assertEquals(total.getString("periodDebit"), total.getString("periodCredit"));
            var allTime = checked("getLedgerTrialBalance", TRIAL + "?ledgerCode=" + LEDGER, null);
            assertItem(allTime, debit, "0", "18000000000000000070", AMOUNT, "9000000000000000070");

            // Force a second server cursor fetch without creating extra journal movements.
            await(env.setup.preparedQuery("""
                    INSERT INTO ledger_account (ledger_code, account_code, name, asset_code, account_type, normal_side,
                        overdraft_policy, created_at, updated_at)
                    WITH RECURSIVE seq AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM seq WHERE n < 501)
                    SELECT ?, CONCAT('zero-', LPAD(n, 3, '0')), 'Zero', 'POINT', 'ASSET', 'DEBIT',
                        'FORBID', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM seq
                    """).execute(Tuple.of(LEDGER)));
            var close = closeBody(LEDGER, today);
            var firstClose = callAsync("POST", CLOSE, close, admin);
            var secondClose = callAsync("POST", CLOSE, close, admin);
            var outcomes = List.of(firstClose.join(), secondClose.join());
            var created = outcomes.stream().filter(res -> res.statusCode() == 201).toList();
            var conflicted = outcomes.stream().filter(res -> res.statusCode() == 409).toList();
            assertEquals(1, created.size(), () -> outcomes.stream().map(res -> res.statusCode() + ":" + res.body()).toList().toString());
            assertEquals(1, conflicted.size(), () -> outcomes.stream().map(res -> res.statusCode() + ":" + res.body()).toList().toString());
            var period = expect(201, created.getFirst());
            contract.validateResponse(ledgerOperations.get("closeLedgerPeriod"), period);
            covered.add("closeLedgerPeriod");
            assertError(409, "CONFLICT", conflicted.getFirst());
            assertEquals(503, period.getInteger("accountCount"));
            assertEquals(6L, period.getLong("entryCount"));
            assertTrue(period.getBoolean("balanced"));
            assertEquals(live.getJsonArray("assetTotals"), period.getJsonArray("assetSummaries"));
            assertError(409, "CONFLICT", call("POST", CLOSE, close, admin));
            fieldError("periodKey", call("POST", CLOSE, closeBody(LEDGER, today.plusDays(1)), admin));
            fieldError("periodKey", call("POST", CLOSE, close.copy().put("periodKey", "2026-02-30"), admin));

            assertClosed(today, call("POST", TRANSACTIONS, posting(LEDGER, debit, credit, "1", "locked"), admin));
            assertClosed(today, call("POST", reversePath(last), reversal("locked-reverse"), admin));
            assertClosed(today, call("POST", ROOT + "/posting-rules/issue/execute",
                    json("ledgerCode", LEDGER, "amount", "1", "idempotencyKey", "locked-rule"), admin));

            var list = checked("listLedgerPeriods", ROOT + "/periods?ledgerCode=" + LEDGER + "&periodType=DAILY&size=1", null);
            assertEquals(1, list.getInteger("pageSize"));
            assertEquals(period, list.getJsonArray("items").getJsonObject(0));
            String id = period.getString("id");
            String selector = "?ledgerCode=" + LEDGER + "&periodId=" + id;
            var snapshot = checked("getLedgerTrialBalance", TRIAL + selector, null);
            assertEquals("SNAPSHOT", snapshot.getString("source"));
            assertEquals(period, snapshot.getJsonObject("period"));
            assertEquals(period.getString("periodStart"), snapshot.getString("from"));
            assertEquals(period.getString("periodEnd"), snapshot.getString("to"));
            assertItem(snapshot, debit, "70", "18000000000000000000", AMOUNT, "9000000000000000070");
            assertTrue(checked("getLedgerTrialBalance", TRIAL + selector + "&assetCode=CNY_CENT", null).getJsonArray("items").isEmpty());
            assertError(404, "NOT_FOUND", call("GET", TRIAL + "?ledgerCode=" + HISTORY + "&periodId=" + id, null, admin));
            fieldError("periodId", call("GET", TRIAL + selector + "&from=" + from, null, admin));
            fieldError("to", call("GET", TRIAL + "?ledgerCode=" + LEDGER + "&from=" + from + "&to=" + from, null, admin));
            verifyCsv(selector, today);
            verifyHistoricalReverse(yesterday);

            for (String path : List.of(ROOT + "/periods", TRIAL + selector, TRIAL + "/export.csv" + selector))
                assertError(403, "FORBIDDEN", call("GET", path, null, viewer));
            assertError(403, "FORBIDDEN", call("POST", CLOSE, close, viewer));
            assertError(403, "FORBIDDEN", call("POST", EXPIRE, null, viewer));

            expiredHold(debit, "manual");
            for (Object limit : List.of(0, 501, "10", 1.5))
                fieldError("limit", call("POST", EXPIRE, json("limit", limit), admin));
            var expired = checked("expireOverdueLedgerHolds", EXPIRE, null);
            assertEquals(1, expired.getInteger("releasedCount"));
            verifyReleased(debit, "manual");
            eventually("SELECT COUNT(*) FROM sys_audit_log WHERE action='expireOverdueLedgerHolds' AND status='SUCCESS'", "1");

            await(env.application.close());
            env.application = null;
            expiredHold(debit, "automatic");
            start("100");
            verifyReleased(debit, "automatic");
            eventually("""
                    SELECT COUNT(*) FROM sys_audit_log WHERE module='ledger' AND action='ledger.hold.auto_expire'
                        AND status='SUCCESS' AND actor_username='system' AND JSON_EXTRACT(detail_json, '$.releasedCount')=1
                    """, "1");
            assertEquals(OPERATIONS, covered);
        }
    }

    private void start(String interval) throws Exception {
        var extension = new LedgerAdminExtension();
        env.application = await(Main.start(env.config(env.port, false, Map.of(
                "APP_LEDGER_EXTENSION_ENABLED", "true", "APP_LEDGER_EXTENSION_HOLD_EXPIRY_MS", interval)), List.of(extension)));
        assertEquals(27, ledgerOperations.size());
        assertEquals(ledgerOperations.keySet(), extension.contractHandlers().keySet());
        admin = login("admin");
    }

    private void verifyCsv(String selector, LocalDate day) throws Exception {
        var csv = call("GET", TRIAL + "/export.csv" + selector, null, admin);
        expect(200, csv);
        assertEquals("text/csv; charset=utf-8", csv.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("attachment; filename=\"ledger-trial-balance-" + LEDGER + "-" + day + ".csv\"",
                csv.headers().firstValue("Content-Disposition").orElseThrow());
        assertEquals("no-store", csv.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("nosniff", csv.headers().firstValue("X-Content-Type-Options").orElseThrow());
        assertTrue(csv.body().startsWith("\uFEFFledger_code,source,period_key,"));
        assertTrue(csv.body().contains(",wallet,'=1+1,ASSET,DEBIT,70,18000000000000000000," + AMOUNT + ",9000000000000000070,"));
        assertEquals(504, csv.body().split("\r\n").length);
        assertTrue(csv.body().endsWith("\r\n"));
        var withoutBom = call("GET", TRIAL + "/export.csv" + selector + "&bom=false", null, admin);
        expect(200, withoutBom);
        assertEquals(csv.body().substring(1), withoutBom.body());
        covered.add("exportLedgerTrialBalanceCsv");
    }

    private void verifyHistoricalReverse(LocalDate yesterday) throws Exception {
        String debit = account(HISTORY, "wallet", "Wallet", "ASSET");
        String credit = account(HISTORY, "source", "Source", "EQUITY");
        String tx = post(HISTORY, debit, credit, "30", "historical").getString("id");
        backdate(tx, yesterday);
        var period = checked("closeLedgerPeriod", CLOSE, closeBody(HISTORY, yesterday));
        assertEquals(2L, period.getLong("entryCount"));
        var reverse = expect(201, call("POST", reversePath(tx), reversal("historical-reversal"), admin));
        assertEquals("REVERSAL", reverse.getString("txType"));
        assertEquals("0", env.sqlString("SELECT balance FROM ledger_account WHERE id=" + debit));
    }

    private void backdate(String transaction, LocalDate day) throws Exception {
        var time = day.atTime(12, 0);
        await(env.setup.preparedQuery("UPDATE ledger_tx SET posted_at=? WHERE id=?").execute(Tuple.of(time, Long.parseLong(transaction))));
        await(env.setup.preparedQuery("UPDATE ledger_entry SET created_at=? WHERE tx_id=?").execute(Tuple.of(time, Long.parseLong(transaction))));
    }

    private void expiredHold(String debit, String key) throws Exception {
        await(env.setup.withTransaction(conn -> conn.preparedQuery("""
                INSERT INTO ledger_hold (ledger_code,idempotency_key,account_id,asset_code,hold_amount,status,
                    payload_hash,expires_at,created_at,updated_at)
                VALUES (?, ?, ?, 'POINT', 10, 'OPEN', SHA2(?,256), UTC_TIMESTAMP(3)-INTERVAL 1 MINUTE,
                    UTC_TIMESTAMP(3)-INTERVAL 2 MINUTE, UTC_TIMESTAMP(3))
                """).execute(Tuple.of(LEDGER, key, Long.parseLong(debit), key)).compose(ignored ->
                conn.preparedQuery("UPDATE ledger_account SET frozen=10 WHERE id=?").execute(Tuple.of(Long.parseLong(debit))))));
    }

    private void verifyReleased(String debit, String key) throws Exception {
        eventually("SELECT status FROM ledger_hold WHERE idempotency_key='" + key + "'", "EXPIRED");
        assertEquals("0", env.sqlString("SELECT frozen FROM ledger_account WHERE id=" + debit));
    }

    private void eventually(String sql, String expected) throws Exception {
        String actual = null;
        for (int attempts = 0; attempts < 60; attempts++) {
            actual = env.sqlString(sql);
            if (expected.equals(actual)) return;
            Thread.sleep(50);
        }
        assertEquals(expected, actual);
    }

    private void createRule() throws Exception {
        expect(201, call("POST", ROOT + "/posting-rules", json("ledgerCode", LEDGER, "ruleCode", "issue",
                "name", "Issue points", "assetCode", "POINT", "txType", "GRANT", "enabled", true,
                "legs", new JsonArray().add(ruleLeg(1, "DEBIT", "wallet")).add(ruleLeg(2, "CREDIT", "source"))), admin));
    }

    private static JsonObject ruleLeg(int order, String direction, String account) {
        return json("legOrder", order, "direction", direction, "accountResolver", "FIXED", "accountRef", account, "calcMode", "FULL");
    }

    private String account(String ledger, String code, String name, String type) throws Exception {
        return expect(201, call("POST", ROOT + "/accounts", json("ledgerCode", ledger, "accountCode", code,
                "name", name, "assetCode", "POINT", "accountType", type), admin)).getString("id");
    }

    private JsonObject post(String ledger, String debit, String credit, String amount, String key) throws Exception {
        return expect(201, call("POST", TRANSACTIONS, posting(ledger, debit, credit, amount, key), admin));
    }

    private static JsonObject posting(String ledger, String debit, String credit, String amount, String key) {
        return json("ledgerCode", ledger, "idempotencyKey", key, "txType", "GRANT",
                "entries", new JsonArray().add(json("accountId", debit, "direction", "DEBIT", "amount", amount))
                        .add(json("accountId", credit, "direction", "CREDIT", "amount", amount)));
    }

    private static String reversePath(String id) { return TRANSACTIONS + "/" + id + "/reverse"; }

    private static JsonObject reversal(String key) { return json("idempotencyKey", key, "memo", "Correction"); }

    private static JsonObject closeBody(String ledger, LocalDate day) {
        return json("ledgerCode", ledger, "periodType", "DAILY", "periodKey", day.toString());
    }

    private static void assertItem(JsonObject trial, String account, String opening, String debit, String credit, String closing) {
        var item = trial.getJsonArray("items").stream().map(JsonObject.class::cast)
                .filter(row -> account.equals(row.getString("accountId"))).findFirst().orElseThrow();
        assertEquals(opening, item.getString("openingBalance"));
        assertEquals(debit, item.getString("periodDebit"));
        assertEquals(credit, item.getString("periodCredit"));
        assertEquals(closing, item.getString("closingBalance"));
    }

    private String login(String username) throws Exception {
        return expect(201, call("POST", "/api/v1/auth/login",
                json("username", username, "password", env.seedPassword), null)).getString("accessToken");
    }

    private JsonObject checked(String operationId, String path, JsonObject request) throws Exception {
        var op = ledgerOperations.get(operationId);
        var body = expect(op.success(), call(op.method().name(), path, request, admin));
        contract.validateResponse(op, body);
        covered.add(operationId);
        return body;
    }

    private HttpResponse<String> call(String method, String path, JsonObject body, String token) throws Exception {
        return client.send(buildRequest(method, path, body, token), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> callAsync(String method, String path, JsonObject body, String token) {
        return client.sendAsync(buildRequest(method, path, body, token), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest buildRequest(String method, String path, JsonObject body, String token) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path)).timeout(Duration.ofSeconds(15));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body.encode())).build();
    }

    private static JsonObject expect(int status, HttpResponse<String> response) {
        assertEquals(status, response.statusCode(), response.body());
        return response.headers().firstValue("Content-Type").orElse("").startsWith("application/json")
                ? new JsonObject(response.body()) : null;
    }

    private static JsonObject assertError(int status, String code, HttpResponse<String> response) {
        var body = expect(status, response);
        assertEquals(code, body.getString("errorCode"));
        return body;
    }

    private static void assertClosed(LocalDate day, HttpResponse<String> response) {
        var body = assertError(409, "LEDGER_PERIOD_CLOSED", response);
        assertTrue(body.getString("message").contains("DAILY " + day));
    }

    private static void fieldError(String field, HttpResponse<String> response) {
        var body = expect(422, response);
        assertEquals(field, body.getJsonArray("fieldErrors").getJsonObject(0).getString("field"));
    }

    private static JsonObject json(Object... entries) {
        var body = new JsonObject();
        for (int index = 0; index < entries.length; index += 2) body.put((String) entries[index], entries[index + 1]);
        return body;
    }
}
