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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@Execution(ExecutionMode.SAME_THREAD)
final class LedgerPostingRuleHttpTest {
    private static final String API = "/api/v1";
    private static final String LEDGER = "rule-ledger";
    private static final String ROOT = "/ledger/posting-rules";
    private static final String PREVIEW = ROOT + "/sale-split/preview";
    private static final String EXECUTE = ROOT + "/sale-split/execute";
    static final Set<String> OPERATIONS = Set.of("listLedgerPostingRules", "createLedgerPostingRule",
            "getLedgerPostingRule", "updateLedgerPostingRule", "updateLedgerPostingRuleEnabled",
            "previewLedgerPostingRule", "executeLedgerPostingRule");

    private final Contract contract = new Contract();
    private final Map<String, Contract.Operation> operations = contract.operations().stream()
            .filter(operation -> operation.path().startsWith(API + ROOT))
            .collect(Collectors.toMap(Contract.Operation::id, operation -> operation));
    private final Set<String> covered = new HashSet<>();
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();

    @Test void validatesCrudPreviewExecuteReplayAndPermissions(@TempDir Path artifacts) throws Exception {
        TestEnvironment.requireServices();
        try (var env = new TestEnvironment(artifacts)) {
            assertTrue(env.sqlVersion().startsWith("8.4."));
            env.provision();
            seedUsers(env);
            var extension = new LedgerAdminExtension();
            env.application = await(Main.start(env.config(env.port, false, Map.of("APP_LEDGER_EXTENSION_ENABLED", "true")), List.of(extension)));
            assertEquals(OPERATIONS, operations.keySet());
            assertEquals(OPERATIONS, extension.contractHandlers().keySet().stream()
                    .filter(name -> name.contains("PostingRule")).collect(Collectors.toSet()));
            String admin = login(env, "admin");
            String viewer = login(env, "rule-viewer");
            String reader = login(env, "rule-reader");
            createAccount(env, admin, "buyer_wallet", "ASSET", "POINT");
            createAccount(env, admin, "merchant_wallet", "REVENUE", "POINT");
            createAccount(env, admin, "platform_fee", "REVENUE", "POINT");
            createAccount(env, admin, "other_asset", "ASSET", "CNY_CENT");

            var create = object("ledgerCode", LEDGER, "ruleCode", "sale-split", "name", "Sale", "assetCode", "POINT",
                    "txType", "TRANSFER", "enabled", true, "legs", legs());
            var request = object("ledgerCode", LEDGER, "amount", "100", "memo", "settlement",
                    "accountParams", object("buyer", "buyer_wallet", "merchant", "merchant_wallet"));
            assertError(403, "FORBIDDEN", send(env, "GET", ROOT, null, viewer));
            assertError(403, "FORBIDDEN", send(env, "POST", PREVIEW, request, viewer));
            assertError(403, "FORBIDDEN", send(env, "POST", ROOT, create, reader));
            assertError(403, "FORBIDDEN", send(env, "POST", EXECUTE, request.copy().put("idempotencyKey", "denied"), reader));

            assertError(404, "LEDGER_ASSET_NOT_FOUND", send(env, "POST", ROOT, create.copy().put("assetCode", "UNKNOWN"), admin));
            var invalid = create.copy().put("legs", new JsonArray().add(legs().getJsonObject(0)));
            assertField("legs", send(env, "POST", ROOT, invalid, admin));
            var duplicateOrder = create.copy();
            duplicateOrder.getJsonArray("legs").getJsonObject(0).put("legOrder", 1);
            assertField("legs/2/legOrder", send(env, "POST", ROOT, duplicateOrder, admin));

            var created = ok(env, admin, "createLedgerPostingRule", ROOT, create);
            String path = ROOT + "/" + created.getString("id");
            assertEquals(1, created.getInteger("version"));
            assertEquals(List.of(1, 2, 3), created.getJsonArray("legs").stream()
                    .map(JsonObject.class::cast).map(leg -> leg.getInteger("legOrder")).toList());
            assertEquals("85", created.getJsonArray("legs").getJsonObject(1).getString("ratioNumerator"));
            assertError(409, "CONFLICT", send(env, "POST", ROOT, create, admin));
            ok(env, admin, "createLedgerPostingRule", ROOT, create.copy().put("ruleCode", "alternate").put("enabled", false));

            var page = ok(env, reader, "listLedgerPostingRules", ROOT + "?ledgerCode=" + LEDGER + "&keyword=Sale&size=1&page=2", null);
            assertEquals(2L, page.getLong("total"));
            assertEquals(1, page.getInteger("pageSize"));
            assertEquals(2L, page.getLong("page"));
            assertEquals(created.getString("id"), page.getJsonArray("items").getJsonObject(0).getString("id"));
            page = ok(env, reader, "listLedgerPostingRules", ROOT + "?ledgerCode=" + LEDGER + "&enabled=false&keyword=alternate", null);
            assertEquals(1L, page.getLong("total"));
            assertEquals("alternate", page.getJsonArray("items").getJsonObject(0).getString("ruleCode"));
            assertEquals(created, ok(env, reader, "getLedgerPostingRule", path, null));
            assertError(404, "NOT_FOUND", send(env, "GET", ROOT + "/18446744073709551615", null, admin));

            var update = create.copy().put("name", "Updated sale").put("description", "Version two");
            update.remove("ledgerCode");
            update.remove("ruleCode");
            assertError(404, "LEDGER_ASSET_NOT_FOUND", send(env, "PUT", path, update.copy().put("assetCode", "UNKNOWN"), admin));
            var updated = ok(env, admin, "updateLedgerPostingRule", path, update);
            assertEquals(2, updated.getInteger("version"));
            assertEquals("Updated sale", updated.getString("name"));
            assertEquals(3, updated.getJsonArray("legs").size());

            assertField("amount", send(env, "POST", PREVIEW, request.copy().put("amount", "9223372036854775808"), reader));
            assertField("accountParams/merchant", send(env, "POST", PREVIEW,
                    request.copy().put("amount", "1").put("accountParams", object("buyer", "buyer_wallet")), reader));
            var badAccount = request.copy().put("accountParams", object("buyer", "buyer_wallet", "merchant", "missing"));
            assertError(404, "LEDGER_ACCOUNT_NOT_FOUND", send(env, "POST", PREVIEW, badAccount, reader));
            var wrongAsset = request.copy().put("accountParams", object("buyer", "other_asset", "merchant", "merchant_wallet"));
            assertField("accountParams/buyer", send(env, "POST", PREVIEW, wrongAsset, reader));
            var preview = ok(env, reader, "previewLedgerPostingRule", PREVIEW, request);
            assertEquals(List.of("100", "85", "15"), amounts(preview));
            assertEquals("100", preview.getString("totalDebit"));
            assertEquals("100", preview.getString("totalCredit"));
            assertTrue(preview.getBoolean("balanced"));
            assertEquals(2, preview.getInteger("ruleVersion"));
            assertEquals("sale-split merchant_wallet 100", preview.getJsonArray("entries").getJsonObject(1).getString("memo"));
            var tiny = ok(env, reader, "previewLedgerPostingRule", PREVIEW, request.copy().put("amount", "1"));
            assertEquals(1, tiny.getInteger("skippedZeroLegs"));
            assertEquals(List.of("1", "1"), amounts(tiny));
            assertEquals("platform_fee", tiny.getJsonArray("entries").getJsonObject(1).getString("accountCode"));
            assertEquals("0", env.sqlString("SELECT COUNT(*) FROM ledger_tx"));

            var execution = request.copy().put("idempotencyKey", "sale:1").put("bizType", "order").put("bizRefId", "one")
                    .put("metadata", object("origin", "test", "ruleCode", "overridden"));
            var disabled = ok(env, admin, "updateLedgerPostingRuleEnabled", path + "/enabled", object("enabled", false));
            assertFalse(disabled.getBoolean("enabled"));
            assertError(409, "CONFLICT", send(env, "POST", EXECUTE, execution, admin));
            assertEquals("0", env.sqlString("SELECT COUNT(*) FROM ledger_tx"));
            assertTrue(ok(env, admin, "updateLedgerPostingRuleEnabled", path + "/enabled", object("enabled", true)).getBoolean("enabled"));

            var posted = ok(env, admin, "executeLedgerPostingRule", EXECUTE, execution);
            assertEquals(List.of("100", "85", "15"), amounts(posted));
            assertEquals("sale-split merchant_wallet 100", posted.getJsonArray("entries").getJsonObject(1).getString("memo"));
            assertEquals(posted, ok(env, admin, "executeLedgerPostingRule", EXECUTE, execution));
            assertError(409, "LEDGER_IDEMPOTENCY_CONFLICT", send(env, "POST", EXECUTE, execution.copy().put("amount", "101"), admin));
            assertEquals("1", env.sqlString("SELECT COUNT(*) FROM ledger_tx"));
            assertEquals("3", env.sqlString("SELECT COUNT(*) FROM ledger_entry"));
            assertEquals("100", env.sqlString("SELECT balance FROM ledger_account WHERE account_code = 'buyer_wallet'"));
            assertEquals("85", env.sqlString("SELECT balance FROM ledger_account WHERE account_code = 'merchant_wallet'"));
            assertEquals("15", env.sqlString("SELECT balance FROM ledger_account WHERE account_code = 'platform_fee'"));
            var metadata = new JsonObject(env.sqlString("SELECT metadata_json FROM ledger_tx"));
            assertEquals(created.getString("id"), metadata.getString("ruleId"));
            assertEquals("sale-split", metadata.getString("ruleCode"));
            assertEquals(2, metadata.getInteger("ruleVersion"));
            assertEquals("100", metadata.getString("inputAmount"));
            assertEquals("test", metadata.getString("origin"));

            await(env.setup.preparedQuery("""
                    INSERT INTO ledger_period (ledger_code, period_type, period_key, period_start, period_end, closed_at)
                    VALUES (?, 'DAILY', DATE_FORMAT(UTC_DATE(), '%Y-%m-%d'), UTC_DATE(), UTC_DATE() + INTERVAL 1 DAY, UTC_TIMESTAMP(3))
                    """).execute(Tuple.of(LEDGER)));
            assertError(409, "LEDGER_PERIOD_CLOSED", send(env, "POST", EXECUTE, execution, admin));
            assertError(409, "LEDGER_PERIOD_CLOSED", send(env, "POST", EXECUTE, execution.copy().put("idempotencyKey", "closed"), admin));
            assertEquals(OPERATIONS, covered);
        }
    }

    private static void seedUsers(TestEnvironment env) throws Exception {
        await(env.setup.query("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'").execute());
        await(env.setup.query("""
                INSERT INTO sys_user (username, nickname, password_hash)
                SELECT 'rule-viewer', 'Viewer', password_hash FROM sys_user WHERE username='admin'
                UNION ALL SELECT 'rule-reader', 'Reader', password_hash FROM sys_user WHERE username='admin'
                """).execute());
        await(env.setup.query("INSERT INTO sys_role (code, name, data_scope) VALUES ('RULE_READER', 'Rule reader', 'ALL')").execute());
        await(env.setup.query("""
                INSERT INTO sys_user_role (user_id, role_id)
                SELECT u.id, r.id FROM sys_user u CROSS JOIN sys_role r WHERE u.username='rule-reader' AND r.code='RULE_READER'
                """).execute());
        await(env.setup.query("""
                INSERT INTO sys_role_menu (role_id, menu_id)
                SELECT r.id, m.id FROM sys_role r CROSS JOIN sys_menu m WHERE r.code='RULE_READER' AND m.permission='ledger:rule:read'
                """).execute());
    }

    private static JsonArray legs() {
        return new JsonArray()
                .add(object("legOrder", 3, "direction", "CREDIT", "accountResolver", "FIXED", "accountRef", "platform_fee", "calcMode", "REMAINDER"))
                .add(object("legOrder", 2, "direction", "CREDIT", "accountResolver", "PARAM", "accountRef", "merchant", "calcMode", "RATIO",
                        "ratioNumerator", "85", "ratioDenominator", "100", "memoTemplate", "{ruleCode} {merchant} {amount}"))
                .add(object("legOrder", 1, "direction", "DEBIT", "accountResolver", "PARAM", "accountRef", "buyer", "calcMode", "FULL"));
    }

    private static List<String> amounts(JsonObject response) {
        return response.getJsonArray("entries").stream().map(JsonObject.class::cast)
                .map(entry -> entry.getString("amount")).toList();
    }

    private void createAccount(TestEnvironment env, String token, String code, String type, String asset) throws Exception {
        var response = send(env, "POST", "/ledger/accounts", object("ledgerCode", LEDGER, "accountCode", code,
                "name", code, "assetCode", asset, "accountType", type), token);
        assertEquals(201, response.statusCode(), response.body());
    }

    private String login(TestEnvironment env, String user) throws Exception {
        var response = send(env, "POST", "/auth/login", object("username", user, "password", env.seedPassword), null);
        assertEquals(201, response.statusCode(), response.body());
        return new JsonObject(response.body()).getString("accessToken");
    }

    private JsonObject ok(TestEnvironment env, String token, String name, String path, JsonObject body) throws Exception {
        var operation = operations.get(name);
        var response = send(env, operation.method().name(), path, body, token);
        assertEquals(operation.success(), response.statusCode(), response.body());
        var json = new JsonObject(response.body());
        contract.validateResponse(operation, json);
        covered.add(name);
        return json;
    }

    private HttpResponse<String> send(TestEnvironment env, String method, String path, JsonObject body, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + API + path)).timeout(Duration.ofSeconds(10));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body.encode())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject assertError(int status, String code, HttpResponse<String> response) {
        assertEquals(status, response.statusCode(), response.body());
        var error = new JsonObject(response.body());
        assertEquals(code, error.getString("errorCode"));
        return error;
    }

    private static void assertField(String field, HttpResponse<String> response) {
        var error = assertError(422, "LEDGER_INVALID_ARGUMENT", response);
        assertEquals(field, error.getJsonArray("fieldErrors").getJsonObject(0).getString("field"));
    }

    private static JsonObject object(Object... fields) {
        var result = new JsonObject();
        for (int index = 0; index < fields.length; index += 2) result.put((String) fields[index], fields[index + 1]);
        return result;
    }
}
