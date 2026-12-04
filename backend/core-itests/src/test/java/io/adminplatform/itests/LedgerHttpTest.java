package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.app.Main;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.adminplatform.http.Contract;
import io.ledger.core.LedgerFacade;
import io.ledger.core.command.CreateHoldCommand;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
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
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class LedgerHttpTest {
    private static final String ROOT = "/api/v1/ledger";
    private static final String LEDGER = "l2-http";
    private static final String BIG = "9007199254740993123";
    private final Contract contract = new Contract();
    private final Map<String, Contract.Operation> operations = contract.operations().stream()
            .filter(op -> op.extension() && op.permission() != null && op.permission().startsWith("ledger:"))
            .collect(Collectors.toMap(Contract.Operation::id, op -> op));
    private final Set<String> covered = new HashSet<>();
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    @TempDir static Path artifacts;
    private TestEnvironment env;
    private LedgerFacade ledger;
    private String admin;
    private String viewer;
    private String readOnly;

    @BeforeAll void initialize() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provision();
        await(env.setup.query("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'").execute());
        String password = UUID.randomUUID().toString();
        String hash = BCrypt.hashpw(password, BCrypt.gensalt(4));
        for (String username : List.of("ledger-viewer", "ledger-reader")) {
            await(env.setup.preparedQuery("INSERT INTO sys_user (username,nickname,password_hash) VALUES (?,?,?)")
                    .execute(Tuple.of(username, username, hash)));
        }
        await(env.setup.query("INSERT INTO sys_role (code,name,data_scope) VALUES ('LEDGER_READER','Ledger reader','ALL')").execute());
        await(env.setup.query("""
                INSERT INTO sys_user_role (user_id,role_id) SELECT u.id,r.id FROM sys_user u CROSS JOIN sys_role r
                WHERE u.username='ledger-reader' AND r.code='LEDGER_READER'
                """).execute());
        await(env.setup.query("""
                INSERT INTO sys_role_menu (role_id,menu_id) SELECT r.id,m.id FROM sys_role r CROSS JOIN sys_menu m
                WHERE r.code='LEDGER_READER' AND (m.permission='ledger:account:read' OR m.component_key='ledger/center')
                """).execute());

        AdminExtension consumer = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                ledger = context.getService(LedgerFacade.class).orElse(null);
            }
        };
        var disabled = await(Main.start(env.config(env.port, false, Map.of("HTTP_TIMEOUT_MS", "6000")), List.of(consumer, new LedgerAdminExtension())));
        try {
            assertNull(ledger);
            assertError(404, "NOT_FOUND", call("GET", ROOT + "/assets", null, null));
        } finally {
            await(disabled.close());
        }
        env.application = await(Main.start(env.config(env.port, false, Map.of(
                "APP_LEDGER_EXTENSION_ENABLED", "true", "APP_LEDGER_EXTENSION_HOLD_EXPIRY_MS", "250",
                "HTTP_TIMEOUT_MS", "6000", "MYSQL_POOL_SIZE", "1")),
                List.of(consumer, new LedgerAdminExtension())));
        assertNotNull(ledger);
        admin = login("admin", env.seedPassword);
        viewer = login("ledger-viewer", password);
        readOnly = login("ledger-reader", password);
    }

    @AfterAll void clean() throws Exception {
        if (env != null) env.close();
    }

    @Test @Order(1) void seedNavigationAndRouteAuthorization() throws Exception {
        assertError(401, "UNAUTHORIZED", call("GET", ROOT + "/assets", null, null));
        assertError(403, "FORBIDDEN", call("GET", ROOT + "/accounts", null, viewer));
        assertEquals(200, call("GET", ROOT + "/accounts", null, readOnly).statusCode());
        assertError(403, "FORBIDDEN", call("POST", ROOT + "/accounts", null, readOnly));
        var nav = call("GET", "/api/v1/menus/nav", null, admin);
        assertEquals(200, nav.statusCode(), nav.body());
        assertTrue(nav.body().contains("\"componentKey\":\"ledger/center\""));
        var assets = new JsonArray(success("listLedgerAssets", "/assets", null));
        assertEquals(Set.of("POINT", "CNY_CENT", "USD_NANO"), assets.stream().map(JsonObject.class::cast)
                .map(asset -> asset.getString("assetCode")).collect(Collectors.toSet()));
        var created = json("createLedgerAsset", "/assets", object("assetCode", "TEST", "name", "Test asset",
                "scale", 2, "symbol", "T", "enabled", false));
        assertFalse(created.getBoolean("enabled"));
        assertTrue(json("updateLedgerAsset", "/assets/TEST", object("name", "Updated", "enabled", true)).getBoolean("enabled"));
        assertError(422, "LEDGER_INVALID_ARGUMENT", call("PATCH", ROOT + "/assets/TEST", object("scale", 3), admin));
    }

    @Test @Order(2) void exactAmountsPostingReversalHoldAndReconciliation() throws Exception {
        var debit = account("wallet", "ASSET");
        var credit = account("source", "EQUITY");
        String debitId = debit.getString("id");
        String creditId = credit.getString("id");
        String debitPath = "/accounts/" + debitId;
        assertEquals("0", debit.getString("available"));
        assertEquals("FROZEN", json("updateLedgerAccountStatus", debitPath + "/status", object("status", "FROZEN")).getString("status"));
        assertEquals("ACTIVE", json("updateLedgerAccountStatus", debitPath + "/status", object("status", "ACTIVE")).getString("status"));
        var page = json("listLedgerAccounts", "/accounts?ledgerCode=" + LEDGER + "&keyword=wallet", null);
        assertEquals(1, page.getLong("page"));
        assertEquals(1, page.getLong("total"));
        assertEquals(debitId, page.getJsonArray("items").getJsonObject(0).getString("id"));

        for (Object invalid : List.of("1e3", "-1", "0", "9223372036854775808", 4)) {
            var error = assertError(422, "LEDGER_INVALID_ARGUMENT",
                    call("POST", ROOT + "/transactions", posting(debitId, creditId, invalid, BIG), admin));
            assertEquals("entries/0/amount", error.getJsonArray("fieldErrors").getJsonObject(0).getString("field"));
        }
        assertError(422, "LEDGER_UNBALANCED_TX", call("POST", ROOT + "/transactions",
                posting(debitId, creditId, "1", "2"), admin));
        var post = posting(debitId, creditId, BIG, BIG);
        var posted = json("postLedgerTransaction", "/transactions", post);
        String txId = posted.getString("id");
        assertEquals(txId, json("postLedgerTransaction", "/transactions", post).getString("id"));
        assertEquals(BIG, posted.getJsonArray("entries").getJsonObject(0).getString("amount"));
        assertEquals("first leg", posted.getJsonArray("entries").getJsonObject(0).getString("memo"));
        assertEquals(BIG, json("getLedgerAccount", debitPath, null).getString("balance"));
        assertEquals(BIG, snapshot(debitPath));
        assertEquals(txId, json("getLedgerTransaction", "/transactions/" + txId, null).getString("id"));
        assertEquals(1, json("listLedgerTransactions", "/transactions?bizRefId=l2-order&postedFrom=2000-01-01T00:00:00.000Z", null).getLong("total"));
        assertEquals(0, json("listLedgerTransactions", "/transactions?postedTo=2000-01-01T00:00:00.000Z", null).getLong("total"));

        // Holds are created by the consumer facade, while operators list or release them through HTTP.
        var hold = await(ledger.holds().createHold(new CreateHoldCommand(LEDGER, "job:reserve",
                Long.parseLong(debitId), "POINT", 10, Instant.now().plusSeconds(60), "job", "job-1", null, null)));
        assertEquals("10", json("getLedgerAccount", debitPath, null).getString("frozen"));
        assertEquals(Long.toString(hold.id()), json("listLedgerHolds", "/holds?status=OPEN&bizRefId=job-1", null)
                .getJsonArray("items").getJsonObject(0).getString("id"));
        String releasePath = "/holds/" + hold.id() + "/void";
        var release = object("idempotencyKey", "job:void", "memo", "release");
        assertEquals("VOIDED", json("voidLedgerHold", releasePath, release).getString("status"));
        assertEquals("VOIDED", json("voidLedgerHold", releasePath, release).getString("status"));
        assertError(409, "LEDGER_IDEMPOTENCY_CONFLICT", call("POST", ROOT + releasePath,
                release.copy().put("memo", "changed"), admin));
        assertEquals("0", json("getLedgerAccount", debitPath, null).getString("frozen"));

        var expires = await(ledger.holds().createHold(new CreateHoldCommand(LEDGER, "auto:reserve",
                Long.parseLong(debitId), "POINT", 1, Instant.now().plusMillis(500), null, null, null, null)));
        for (int attempt = 0; attempt < 100; attempt++) {
            if (await(ledger.holds().getHold(expires.id())).status().name().equals("EXPIRED")) break;
            Thread.sleep(50);
        }
        assertEquals("EXPIRED", await(ledger.holds().getHold(expires.id())).status().name());

        var reversed = json("reverseLedgerTransaction", "/transactions/" + txId + "/reverse",
                object("idempotencyKey", "reverse:posting", "memo", "correct"));
        assertEquals(txId, reversed.getString("reversalOfTxId"));
        assertEquals(reversed.getString("id"), json("getLedgerTransaction", "/transactions/" + txId, null).getString("reversedByTxId"));
        assertEquals("0", snapshot(debitPath));
        assertEquals("0", json("getLedgerAccount", debitPath, null).getString("balance"));
        assertError(409, "LEDGER_ALREADY_REVERSED", call("POST", ROOT + "/transactions/" + txId + "/reverse",
                object("idempotencyKey", "reverse:other", "memo", "duplicate"), admin));

        var report = json("reconcileLedger", "/reconcile", object("ledgerCode", LEDGER));
        assertTrue(report.getBoolean("balanced"));
        assertEquals("18014398509481986246", report.getJsonArray("trialBalanceResults").getJsonObject(0).getString("totalDebit"));
        var implemented = new HashSet<>(operations.keySet());
        assertTrue(implemented.containsAll(LedgerPeriodAndHoldHttpTest.OPERATIONS));
        assertTrue(implemented.containsAll(LedgerPostingRuleHttpTest.OPERATIONS));
        implemented.removeAll(LedgerPeriodAndHoldHttpTest.OPERATIONS);
        implemented.removeAll(LedgerPostingRuleHttpTest.OPERATIONS);
        assertEquals(implemented, covered);
    }

    private JsonObject account(String code, String type) throws Exception {
        return json("createLedgerAccount", "/accounts", object("ledgerCode", LEDGER, "accountCode", code, "name", code,
                "assetCode", "POINT", "accountType", type));
    }

    private String snapshot(String accountPath) throws Exception {
        return json("listLedgerAccountEntries", accountPath + "/entries", null)
                .getJsonArray("items").getJsonObject(0).getString("balanceAfter");
    }

    private static JsonObject posting(String debit, String credit, Object amount, String other) {
        return object("ledgerCode", LEDGER, "idempotencyKey", "posting", "bizRefId", "l2-order", "txType", "GRANT",
                "entries", new JsonArray().add(object("accountId", debit, "direction", "DEBIT", "amount", amount, "memo", "first leg"))
                        .add(object("accountId", credit, "direction", "CREDIT", "amount", other)));
    }

    private String login(String user, String password) throws Exception {
        var response = call("POST", "/api/v1/auth/login", object("username", user, "password", password), null);
        assertEquals(201, response.statusCode(), response.body());
        return new JsonObject(response.body()).getString("accessToken");
    }

    private JsonObject json(String operation, String path, JsonObject body) throws Exception {
        return new JsonObject(success(operation, path, body));
    }

    private String success(String operation, String path, JsonObject body) throws Exception {
        var op = operations.get(operation);
        var response = call(op.method().name(), ROOT + path, body, admin);
        assertEquals(op.success(), response.statusCode(), response.body());
        contract.validateResponse(op, Json.decodeValue(response.body()));
        covered.add(operation);
        return response.body();
    }

    private HttpResponse<String> call(String method, String path, JsonObject body, String access) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path)).timeout(Duration.ofSeconds(10));
        if (access != null) request.header("Authorization", "Bearer " + access);
        if (body != null) request.header("Content-Type", "application/json");
        return client.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body.encode())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject assertError(int status, String code, HttpResponse<String> response) {
        assertEquals(status, response.statusCode(), response.body());
        var error = new JsonObject(response.body());
        assertEquals(status, error.getInteger("status"));
        assertEquals(code, error.getString("errorCode"));
        assertNotNull(error.getString("message"));
        assertEquals(response.headers().firstValue("X-Request-Id").orElseThrow(), error.getString("requestId"));
        return error;
    }

    private static JsonObject object(Object... fields) {
        var object = new JsonObject();
        for (int index = 0; index < fields.length; index += 2) object.put((String) fields[index], fields[index + 1]);
        return object;
    }
}
