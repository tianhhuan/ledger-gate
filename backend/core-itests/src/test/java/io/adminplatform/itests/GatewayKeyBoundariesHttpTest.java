package io.adminplatform.itests;

import io.adminplatform.api.AdminExtension;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.UserLifecycle;
import io.adminplatform.app.Main;
import io.adminplatform.extension.gateway.AiGatewayExtension;
import io.adminplatform.extension.gateway.GwCryptoService;
import io.adminplatform.extension.gateway.GwLedgerBridge;
import io.adminplatform.extension.gateway.VirtualKeyCodec;
import io.adminplatform.extension.ledger.LedgerAdminExtension;
import io.ledger.core.LedgerFacade;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

import static io.adminplatform.itests.TestEnvironment.await;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
final class GatewayKeyBoundariesHttpTest {
    private static final String GW = "/api/v1/gw";
    private static final String MASTER = TestEnvironment.randomGatewayMasterKey();
    private static final String CHAT = "/v1/chat/completions";
    private static final String MODELS = "/v1/models";
    private static final String XFF = "203.0.113.99, ::ffff:198.51.100.7, 127.0.0.2";
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    @TempDir static Path artifacts;
    private TestEnvironment env;
    private Vertx appVertx;
    private Pool appPool;
    private LedgerFacade ledger;
    private HttpServer upstream;
    private String admin;

    @BeforeAll void start() throws Exception {
        TestEnvironment.requireServices();
        env = new TestEnvironment(artifacts);
        env.provisionGateway();
        sql("UPDATE sys_config SET config_value='false' WHERE config_key='auth.captcha.enabled'");
        upstream = await(env.vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(input -> {
            if (input.toJsonObject().getBoolean("stream", false)) {
                request.response().putHeader("Content-Type", "text/event-stream").end("""
                        data: {"choices":[{"delta":{"content":"hello"}}]}

                        data: {"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":2,"total_tokens":9}}

                        data: [DONE]

                        """);
            } else {
                request.response().putHeader("Content-Type", "application/json").end("""
                        {"id":"chat-g82","object":"chat.completion","model":"chat-upstream","choices":[],
                         "usage":{"prompt_tokens":7,"completion_tokens":2,"total_tokens":9}}
                        """);
            }
        })).listen(0, "127.0.0.1"));
        var encrypted = new GwCryptoService(MASTER).encrypt("mock-g82-upstream");
        long provider = sql("""
                INSERT INTO gw_provider (name,protocol,base_url,api_key_ciphertext,api_key_iv,api_key_masked,default_headers_json,created_at,updated_at)
                VALUES ('g82','OPENAI',?,?,?,'***',JSON_OBJECT(),UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, "http://127.0.0.1:" + upstream.actualPort(), encrypted.ciphertext(), encrypted.iv())
                .property(MySQLClient.LAST_INSERTED_ID);
        long chatRoute = sql("""
                INSERT INTO gw_model_route (model_code,display_name,route_type,pricing_mode,input_price_nano_usd,output_price_nano_usd,created_at,updated_at)
                VALUES ('g82-chat','G8-2 Chat','CHAT','TOKEN',1000000,2000000,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """).property(MySQLClient.LAST_INSERTED_ID);
        sql("""
                INSERT INTO gw_model_route (model_code,display_name,route_type,pricing_mode,created_at,updated_at)
                VALUES ('g82-video','G8-2 Video','VIDEO','TOKEN',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
        sql("INSERT INTO gw_route_target (route_id,provider_id,upstream_model,created_at,updated_at) VALUES (?,?,'chat-upstream',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))", chatRoute, provider);
        var capture = new AdminExtension() {
            @Override public void initialize(ExtensionContext context) {
                appVertx = context.getService(Vertx.class).orElseThrow();
                appPool = context.getService(Pool.class).orElseThrow();
                ledger = context.getService(LedgerFacade.class).orElseThrow();
            }
        };
        var flags = Map.of("APP_LEDGER_EXTENSION_ENABLED", "true", "APP_AI_GATEWAY_EXTENSION_ENABLED", "true",
                "APP_AI_GATEWAY_EXTENSION_MASTER_KEY", MASTER,
                "APP_AI_GATEWAY_EXTENSION_TRUSTED_PROXIES", "127.0.0.0/8",
                "APP_AI_GATEWAY_EXTENSION_SNAPSHOT_REFRESH_MS", "60000",
                "APP_AI_GATEWAY_EXTENSION_INGESTION_FLUSH_INTERVAL_MS", "100",
                "HTTP_INSTANCES", "1", "HTTP_TIMEOUT_MS", "25000", "MYSQL_POOL_SIZE", "2");
        env.application = await(Main.start(env.config(env.port, false, flags),
                List.of(new LedgerAdminExtension(), new AiGatewayExtension(), capture)));
        await(new GwLedgerBridge(ledger).grantDept(1, YearMonth.now(ZoneOffset.UTC), 1_000_000_000L, "g8-2-budget"));
        admin = expect(201, call("POST", "/api/v1/auth/login", new JsonObject().put("username", "admin")
                .put("password", env.seedPassword), null, null)).getString("accessToken");
    }

    @AfterAll void stop() throws Exception {
        try {
            if (upstream != null) await(upstream.close());
        } finally {
            if (env != null) env.close();
        }
    }

    @Test @Order(0) void metricsIsUnavailableWithoutToken() throws Exception {
        assertEquals(404, status(call("GET", "/metrics", null, null, null)));
    }

    @Test @Order(1) void keyAndProjectPoliciesRoundTripAndApprovalAppliesThem() throws Exception {
        var invalid = policy(keyBody("invalid")).put("allowedCidrs", new JsonArray().add("localhost/32"));
        assertFieldError(call("POST", GW + "/keys", invalid, admin, null), "allowedCidrs");
        var input = policy(keyBody("policies"));
        var key = expect(201, call("POST", GW + "/keys", input, admin, null));
        assertPolicy(key, 14);
        String path = GW + "/keys/" + key.getString("id");
        assertPolicy(expect(200, call("GET", path, null, admin, null)), 14);
        var listed = expect(200, call("GET", GW + "/keys?keyword=policies", null, admin, null));
        assertPolicy(listed.getJsonArray("items").getJsonObject(0), 14);
        var update = keyBody("policies-edited");
        for (String field : List.of("keyType", "ownerUserId", "deptId")) update.remove(field);
        assertPolicy(expect(200, call("PUT", path, update, admin, null)), 14);
        assertPolicy(expect(200, call("PUT", path, update.putNull("maxConcurrentRequests"), admin, null)), null);
        var cleared = expect(200, call("PUT", path, update.put("allowedCidrs", new JsonArray())
                .put("allowedRouteTypes", new JsonArray()), admin, null));
        assertTrue(cleared.getJsonArray("allowedCidrs").isEmpty());
        assertTrue(cleared.getJsonArray("allowedRouteTypes").isEmpty());

        var projectBody = new JsonObject().put("projectCode", "g82-project").put("deptId", "1")
                .put("name", "G8-2 Project").put("monthlyBudgetNanoUsd", "100").put("maxConcurrentRequests", 19);
        var project = expect(201, call("POST", GW + "/projects", projectBody, admin, null));
        String projectPath = GW + "/projects/" + project.getString("id");
        assertEquals(19, project.getInteger("maxConcurrentRequests"));
        assertEquals(19, expect(200, call("GET", projectPath, null, admin, null)).getInteger("maxConcurrentRequests"));
        var projects = expect(200, call("GET", GW + "/projects?keyword=G8-2", null, admin, null));
        assertEquals(19, projects.getJsonArray("items").getJsonObject(0).getInteger("maxConcurrentRequests"));
        assertEquals(19, expect(200, call("PUT", projectPath, new JsonObject().put("name", "Updated"), admin, null))
                .getInteger("maxConcurrentRequests"));
        assertNull(expect(200, call("PUT", projectPath, new JsonObject().putNull("maxConcurrentRequests"), admin, null))
                .getInteger("maxConcurrentRequests"));

        var payload = policy(keyBody("approved-service"));
        for (String field : List.of("keyType", "deptId")) payload.remove(field);
        var approvalRequest = new JsonObject().put("requestType", "SERVICE_KEY_ISSUE").put("deptId", "1")
                .put("reason", "Issue a service key with endpoint policies");
        assertFieldError(call("POST", GW + "/approvals", approvalRequest.copy().put("payload",
                payload.copy().put("allowedCidrs", new JsonArray().add("198.51.100.0/40"))), admin, null), "allowedCidrs");
        var approval = expect(201, call("POST", GW + "/approvals", approvalRequest.put("payload", payload), admin, null));
        assertPolicy(approval.getJsonObject("payload"), 14);
        var decision = expect(200, call("POST", GW + "/approvals/" + approval.getString("id") + "/approve",
                new JsonObject().put("reviewComment", "Approved"), admin, null));
        String issuedId = decision.getJsonObject("approval").getJsonObject("executionResult").getString("issuedKeyId");
        var issued = expect(200, call("GET", GW + "/keys/" + issuedId, null, admin, null));
        assertEquals("SERVICE", issued.getString("keyType"));
        assertPolicy(issued, 14);
        var stored = row("SELECT * FROM gw_virtual_key WHERE id=?", Long.parseLong(issuedId));
        assertEquals(new JsonArray().add("CHAT"), stored.getJsonArray("allowed_route_types_json"));
        assertEquals(new JsonArray().add("198.51.100.0/24"), stored.getJsonArray("allowed_cidrs_json"));
        assertEquals(14, stored.getInteger("max_concurrent_requests"));
    }

    @Test @Order(2) void rotatesImmediatelyAndGraceKeysShareBillingThenRevokesBothWays() throws Exception {
        var created = createKey(policy(keyBody("rotation").put("totalQuotaNanoUsd", "22")));
        String path = keyPath(created);
        String first = created.getString("plaintextKey");
        var immediate = rotate(path, null);
        assertCleared(immediate);
        assertEquals(401, status(models(first)));
        String second = immediate.getString("plaintextKey");
        assertEquals(200, status(models(second)));
        var zero = rotate(path, 0);
        assertCleared(zero);
        assertEquals(401, status(models(second)));
        String old = zero.getString("plaintextKey");
        var dual = rotate(path, 300);
        String primary = dual.getString("plaintextKey");
        assertTrue(dual.getBoolean("secondaryKeyActive"));
        assertEquals(zero.getString("keyPrefix"), dual.getString("secondaryKeyPrefix"));
        assertTrue(Instant.parse(dual.getString("secondaryKeyExpiresAt")).isAfter(Instant.now().plusSeconds(285)));
        assertFalse(dual.encode().contains(old));
        var stored = row("SELECT * FROM gw_virtual_key WHERE id=?", keyId(created));
        assertTrue(VirtualKeyCodec.sha256(old).equals(stored.getString("secondary_key_hash")));
        assertTrue(VirtualKeyCodec.sha256(primary).equals(stored.getString("key_hash")));

        assertEquals(200, status(models(old)));
        assertEquals(200, status(models(primary)));
        assertEquals(200, status(chat(old)));
        assertEquals(200, status(chat(primary)));
        long id = keyId(created);
        eventually(() -> row("""
                SELECT COUNT(*) FROM gw_usage_log WHERE virtual_key_id=? AND owner_user_id=1 AND dept_id=1
                    AND billed_nano_usd=11 AND ledger_batch_id IS NOT NULL AND client_ip='198.51.100.7'
                """, id).getLong(0) == 2);
        assertEquals(429, status(chat(old)));
        assertEquals(429, status(chat(primary)));

        for (int attempt = 0; attempt < 2; attempt++) {
            var revoked = expect(200, call("POST", path + "/revoke-secondary", null, admin, null));
            assertCleared(revoked);
            assertFalse(revoked.containsKey("plaintextKey"));
            assertEquals(401, status(models(old)));
            assertEquals(200, status(models(primary)));
        }
        var next = rotate(path, 300);
        var latest = rotate(path, 300);
        assertEquals(401, status(models(primary)));
        assertEquals(200, status(models(next.getString("plaintextKey"))));
        assertEquals(200, status(models(latest.getString("plaintextKey"))));
        assertCleared(expect(200, call("POST", path + "/revoke", null, admin, null)));
        assertEquals(401, status(models(next.getString("plaintextKey"))));
        assertEquals(401, status(models(latest.getString("plaintextKey"))));
        assertClearedInDb(id);
        assertEquals(409, status(call("POST", path + "/revoke-secondary", null, admin, null)));
        assertEquals(409, status(call("POST", path + "/rotate", null, admin, null)));
    }

    @Test @Order(3) void enforcesPoliciesForDataPlaneAndClearsSecondaryOnUserLifecycle() throws Exception {
        var created = createKey(policy(keyBody("entrypoints")));
        String key = created.getString("plaintextKey");
        assertEquals(200, status(chat(key)));
        var stream = call("POST", CHAT, chatBody().put("stream", true), key, XFF);
        assertEquals(200, status(stream));
        assertTrue(stream.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
        assertTrue(stream.body().contains("data: [DONE]"));
        assertEquals(200, status(models(key)));
        assertEquals(200, status(call("GET", "/v1beta/models", null, key, XFF)));
        for (String endpoint : List.of("/v1/embeddings", "/v1/images/generations", "/v1/images/edits",
                "/v1/audio/speech", "/v1/audio/transcriptions", "/v1/videos")) {
            assertProtocolError("ROUTE_TYPE_NOT_ALLOWED", call("POST", endpoint, new JsonObject(), key, XFF));
        }
        assertProtocolError("ROUTE_TYPE_NOT_ALLOWED", call("POST", "/v1/images/edits",
                new JsonObject().put("async", true), key, XFF));
        var geminiError = expect(403, call("POST", "/v1beta/models/g82-video:predictLongRunning", new JsonObject(), key, XFF))
                .getJsonObject("error");
        assertEquals("ROUTE_TYPE_NOT_ALLOWED", geminiError.getJsonArray("details").getJsonObject(0).getString("reason"));
        for (String endpoint : List.of(MODELS, "/v1beta/models", "/v1/videos/absent", "/v1/videos/absent/content",
                "/v1/media/absent/content", "/v1beta/operations/absent")) {
            assertEquals(403, status(call("GET", endpoint, null, key, "203.0.113.2")), endpoint);
        }
        for (String endpoint : List.of("/v1/videos/absent", "/v1/videos/absent/content", "/v1/media/absent/content",
                "/v1beta/operations/absent")) {
            assertEquals(404, status(call("GET", endpoint, null, key, XFF)), endpoint);
        }
        assertProtocolError("IP_NOT_ALLOWED", call("GET", MODELS, null, key, "198.51.100.7, malformed, 127.0.0.2"));
        assertProtocolError("IP_NOT_ALLOWED", call("POST", CHAT, chatBody(), key, null));

        long userId = sql("""
                INSERT INTO sys_user (username,nickname,dept_id,password_hash,enabled)
                SELECT 'g82-disabled','G82 disabled',dept_id,password_hash,1 FROM sys_user WHERE id=1
                """).property(MySQLClient.LAST_INSERTED_ID);
        var personal = createKey(keyBody("lifecycle").put("keyType", "PERSONAL").put("ownerUserId", Long.toString(userId)));
        var dual = rotate(keyPath(personal), 300);
        assertEquals(200, status(models(personal.getString("plaintextKey"))));
        appVertx.eventBus().publish(UserLifecycle.ADDRESS, new JsonObject().put("eventType", UserLifecycle.USER_DISABLED)
                .put("userId", Long.toString(userId)));
        eventually(() -> status(models(dual.getString("plaintextKey"))) == 401);
        assertEquals(401, status(models(personal.getString("plaintextKey"))));
        assertClearedInDb(keyId(personal));
    }

    @Test @Order(4) void verifiesDualAuthenticationPolicyRejectionsAndNaturalExpiryWithPoolClosed() throws Exception {
        var created = createKey(policy(keyBody("closed-pool")));
        String old = created.getString("plaintextKey");
        assertEquals(200, status(chat(old))); // Warm existing Redis spend and department counters.
        eventually(() -> row("SELECT COUNT(*) FROM gw_usage_log WHERE virtual_key_id=? AND ledger_batch_id IS NOT NULL",
                keyId(created)).getLong(0) == 1);
        var dual = rotate(keyPath(created), 3);
        String primary = dual.getString("plaintextKey");
        Instant expires = Instant.parse(dual.getString("secondaryKeyExpiresAt"));
        assertTrue(dual.getBoolean("secondaryKeyActive"));
        await(appPool.close());

        assertEquals(200, status(models(primary)));
        assertEquals(200, status(models(old)));
        assertEquals(200, status(chat(primary)));
        assertProtocolError("IP_NOT_ALLOWED", call("GET", MODELS, null, old, "203.0.113.2"));
        assertProtocolError("ROUTE_TYPE_NOT_ALLOWED", call("POST", "/v1/videos", new JsonObject(), primary, XFF));
        assertProtocolError("ROUTE_TYPE_NOT_ALLOWED", call("POST", "/v1/embeddings", new JsonObject(), old, XFF));
        Duration remaining = Duration.between(Instant.now(), expires);
        assertFalse(remaining.isNegative(), "The short grace period should remain active after policy checks");
        Thread.sleep(remaining.plusMillis(1));
        assertEquals(401, status(models(old)));
        assertEquals(401, status(call("GET", "/v1/media/absent/content", null, old, XFF)));
        assertEquals(200, status(models(primary)));
    }

    private JsonObject createKey(JsonObject body) throws Exception {
        return expect(201, call("POST", GW + "/keys", body, admin, null));
    }

    private JsonObject rotate(String path, Integer grace) throws Exception {
        var response = call("POST", path + "/rotate",
                grace == null ? null : new JsonObject().put("gracePeriodSeconds", grace), admin, null);
        var key = expect(200, response);
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null));
        assertTrue(key.getString("plaintextKey").startsWith("sk-hub-"));
        return key;
    }

    private HttpResponse<String> models(String key) throws Exception { return call("GET", MODELS, null, key, XFF); }
    private HttpResponse<String> chat(String key) throws Exception { return call("POST", CHAT, chatBody(), key, XFF); }

    private static JsonObject chatBody() {
        return new JsonObject().put("model", "g82-chat").put("messages", new JsonArray()
                .add(new JsonObject().put("role", "user").put("content", "hello")));
    }

    private HttpResponse<String> call(String method, String path, JsonObject body, String token, String xff) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + env.port + path)).timeout(Duration.ofSeconds(30));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (xff != null) request.header("X-Forwarded-For", xff);
        if (body != null) request.header("Content-Type", "application/json");
        return http.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body.encode())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonObject expect(int status, HttpResponse<String> response) {
        assertEquals(status, status(response), () -> response.request().method() + " " + response.uri()
                + (response.statusCode() >= 400 ? " " + response.body() : ""));
        return new JsonObject(response.body());
    }

    private static int status(HttpResponse<?> response) { return response.statusCode(); }

    private static void assertProtocolError(String code, HttpResponse<String> response) {
        assertEquals(code, expect(403, response).getJsonObject("error").getString("code"));
    }

    private static void assertFieldError(HttpResponse<String> response, String field) {
        assertTrue(expect(400, response).getJsonArray("fieldErrors").encode().contains(field));
    }

    private static JsonObject policy(JsonObject key) {
        return key.put("allowedRouteTypes", new JsonArray().add("CHAT").add("CHAT"))
                .put("allowedCidrs", new JsonArray().add("198.51.100.0/24").add("198.51.100.0/24"))
                .put("maxConcurrentRequests", 14);
    }

    private static JsonObject keyBody(String name) {
        return new JsonObject().put("name", name).put("keyType", "SERVICE").put("ownerUserId", "1").put("deptId", "1")
                .put("allowedModels", new JsonArray()).putNull("rpmLimit").putNull("tpmLimit").putNull("maxConcurrentJobs")
                .putNull("monthlyQuotaNanoUsd").putNull("totalQuotaNanoUsd").putNull("expiresAt");
    }

    private static void assertPolicy(JsonObject key, Integer max) {
        assertEquals(new JsonArray().add("CHAT"), key.getJsonArray("allowedRouteTypes"));
        assertEquals(new JsonArray().add("198.51.100.0/24"), key.getJsonArray("allowedCidrs"));
        assertTrue(key.containsKey("maxConcurrentRequests"));
        assertEquals(max, key.getInteger("maxConcurrentRequests"));
    }

    private static void assertCleared(JsonObject key) {
        assertFalse(key.getBoolean("secondaryKeyActive"));
        assertNull(key.getString("secondaryKeyPrefix"));
        assertNull(key.getString("secondaryKeyExpiresAt"));
    }

    private void assertClearedInDb(long id) throws Exception {
        var row = row("SELECT secondary_key_hash,secondary_key_prefix,secondary_key_expires_at FROM gw_virtual_key WHERE id=?", id);
        for (int i = 0; i < 3; i++) assertNull(row.getValue(i));
    }

    private static long keyId(JsonObject key) { return Long.parseLong(key.getString("id")); }
    private static String keyPath(JsonObject key) { return GW + "/keys/" + key.getString("id"); }

    private RowSet<Row> sql(String query, Object... args) throws Exception {
        return await(env.setup.preparedQuery(query).execute(Tuple.from(args)), 30);
    }

    private Row row(String query, Object... args) throws Exception { return sql(query, args).iterator().next(); }

    private static void eventually(CheckedCondition condition) throws Exception {
        Instant deadline = Instant.now().plusSeconds(10);
        do {
            if (condition.check()) return;
            Thread.sleep(30);
        } while (Instant.now().isBefore(deadline));
        fail("Condition did not become true within 10 seconds");
    }

    @FunctionalInterface
    private interface CheckedCondition {
        boolean check() throws Exception;
    }
}
