package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.http.Contract;
import io.adminplatform.runtime.AppConfig;
import io.ledger.core.LedgerFacade;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.redis.client.Redis;
import io.vertx.sqlclient.Pool;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

final class GatewayControlPlaneTest {
    @Test
    void mountsAllGatewayContractOperations() throws Exception {
        var gateway = new AiGatewayExtension();
        assertEquals("APP_AI_GATEWAY_EXTENSION_ENABLED", gateway.enableFlag());
        assertTrue(gateway.contractHandlers().isEmpty());
        AppConfig defaults = AppConfig.from(Map.of(
                "APP_JWT_SECRET", "unit-test-secret-that-is-at-least-32-bytes",
                "REDIS_URL", "redis://localhost:6379",
                "MYSQL_HOST", "localhost", "MYSQL_DATABASE", "test", "MYSQL_USER", "test", "MYSQL_PASSWORD", "test"));
        assertFalse(defaults.enabledExtensionFlags().contains(gateway.enableFlag()));
        Vertx vertx = Vertx.vertx();
        try {
            var context = new ExtensionContext(Map.of("APP_AI_GATEWAY_EXTENSION_MASTER_KEY",
                    "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="));
            Pool pool = unusedService(Pool.class);
            context.registerService(Vertx.class, vertx);
            context.registerService(Pool.class, pool);
            context.registerService(Redis.class, unusedService(Redis.class));
            context.registerService(LedgerFacade.class, new LedgerFacade(pool));
            gateway.initialize(context);

            var operations = new Contract().operations().stream().filter(op -> op.module().equals("gw")).toList();
            assertEquals(65, operations.size());
            assertTrue(operations.stream().allMatch(Contract.Operation::extension));
            assertEquals(40, operations.stream().map(Contract.Operation::permission).distinct().count());
            assertEquals(operations.stream().map(Contract.Operation::id).collect(Collectors.toSet()),
                    gateway.contractHandlers().keySet());
            assertEquals(Set.of("gwCreateKey", "gwRotateKey", "gwIssueMonitorTicket", "gwStreamTraffic", "approveGwApproval"),
                    operations.stream().filter(Contract.Operation::noStore).map(Contract.Operation::id).collect(Collectors.toSet()));
        } finally {
            await(gateway.stop());
            await(vertx.close());
        }
    }

    @Test
    void providerProbeUsesProtocolHeadersAndNeverEchoesResponseBodyOrFollowsRedirects() throws Exception {
        Vertx vertx = Vertx.vertx();
        WebClient client = WebClient.create(vertx);
        try {
            var requests = new LinkedBlockingQueue<JsonObject>();
            var server = await(vertx.createHttpServer().requestHandler(request -> {
                requests.add(capture(request));
                if (request.path().startsWith("/redirect/")) {
                    request.response().setStatusCode(302).putHeader("Location", "/leaked").end();
                } else if (request.path().startsWith("/timeout/")) {
                    vertx.setTimer(500L, ignored -> request.response().end());
                } else if (request.path().equals("/v1beta/models")) {
                    request.response().setStatusCode(401).end("sensitive upstream detail test-credential");
                } else {
                    request.response().end();
                }
            }).listen(0, "127.0.0.1"));
            String base = "http://127.0.0.1:" + server.actualPort();
            var provider = new GwProviders(null, client, null, null, new GwKeyCooldownTracker());
            var headers = new JsonObject().put("x-example", "value");
            assertTrue(await(provider.probe("OPENAI", base, 2000, headers, () -> "test-credential")).getBoolean("ok"));
            JsonObject openai = requests.poll(1, TimeUnit.SECONDS);
            assertNotNull(openai);
            assertEquals("/v1/models", openai.getString("uri"));
            assertEquals("Bearer test-credential", openai.getString("authorization"));
            assertEquals("value", openai.getString("x-example"));

            assertTrue(await(provider.probe("ANTHROPIC", base, 2000, headers, () -> "test-credential")).getBoolean("ok"));
            JsonObject anthropic = requests.poll(1, TimeUnit.SECONDS);
            assertNotNull(anthropic);
            assertEquals("/v1/models", anthropic.getString("uri"));
            assertEquals("test-credential", anthropic.getString("x-api-key"));
            assertEquals("2023-06-01", anthropic.getString("anthropic-version"));

            JsonObject result = await(provider.probe("GEMINI", base, 2000, headers, () -> "test-credential"));
            assertFalse(result.getBoolean("ok"));
            assertEquals(401, result.getInteger("httpStatus"));
            assertFalse(result.encode().contains("test-credential"));
            assertFalse(result.encode().contains("sensitive upstream detail"));
            var contract = new Contract();
            contract.validateResponse(contract.operations().stream().filter(op -> op.id().equals("gwTestProvider"))
                    .findFirst().orElseThrow(), result);
            JsonObject gemini = requests.poll(1, TimeUnit.SECONDS);
            assertNotNull(gemini);
            assertEquals("/v1beta/models", gemini.getString("uri"));
            assertEquals("test-credential", gemini.getString("x-goog-api-key"));

            JsonObject redirected = await(provider.probe("OPENAI", base + "/redirect", 1000, headers, () -> "test-credential"));
            assertEquals(302, redirected.getInteger("httpStatus"));
            assertEquals("/redirect/v1/models", requests.remove().getString("uri"));
            assertTrue(requests.isEmpty());

            JsonObject timedOut = await(provider.probe("OPENAI", base + "/timeout", 50, headers, () -> "test-credential"));
            assertFalse(timedOut.getBoolean("ok"));
            assertNull(timedOut.getInteger("httpStatus"));
        } finally {
            client.close();
            await(vertx.close());
        }
    }

    @Test
    void keyScopeAndTemplatesRejectSelfServiceBypasses() {
        var self = new GwScope(DataScope.SELF, 4, Set.of());
        assertTrue(self.managesKey("PERSONAL", 4, 3));
        assertFalse(self.managesKey("PERSONAL", 5, 3));
        assertFalse(self.managesKey("SERVICE", 4, 3));
        var custom = new GwScope(DataScope.CUSTOM, 4, Set.of(3L, 7L));
        assertTrue(custom.managesKey("SERVICE", 5, 7));
        assertFalse(custom.managesKey("PERSONAL", 4, 8));
        var template = new GwKeyTemplates(20L, 30, 60, 0);
        template.check(20L, 30, 60, 0);
        ApiException omitted = assertThrows(ApiException.class, () -> template.check(null, 30, 60, 0));
        assertEquals(422, omitted.status());
        assertEquals("monthlyQuotaNanoUsd", omitted.field());
        ApiException unlimited = assertThrows(ApiException.class, () -> template.check(20L, null, 60, 0));
        assertEquals("rpmLimit", unlimited.field());
        ApiException over = assertThrows(ApiException.class, () -> template.check(20L, 30, 60, 1));
        assertEquals("maxConcurrentJobs", over.field());
    }

    @Test
    void limitsIndividualAmountsToLongAndKeepsAggregateArithmeticExact() {
        var body = new JsonObject().put("amount", Long.toString(Long.MAX_VALUE));
        assertEquals(Long.MAX_VALUE, GwHttpSupport.amount(body, "amount"));
        var total = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE);
        ApiException overflow = assertThrows(ApiException.class,
                () -> GwHttpSupport.amount(body.put("amount", total.toString()), "amount"));
        assertEquals("amount", overflow.field());
        var snapshot = GwLedgerBridge.monthlyAmounts(9, Long.MIN_VALUE, 7, total);
        assertEquals("9223372036854775808", snapshot.budgetLimitNanoUsd());
        assertEquals("18446744073709551616", snapshot.spentNanoUsd());
        assertEquals("7", snapshot.frozenNanoUsd());
        assertEquals("-9223372036854775815", snapshot.availableNanoUsd());
    }

    private static JsonObject capture(HttpServerRequest request) {
        var result = new JsonObject().put("uri", request.uri());
        for (String header : Set.of("authorization", "x-api-key", "x-goog-api-key", "anthropic-version", "x-example"))
            result.put(header, request.getHeader(header));
        return result;
    }

    private static <T> T unusedService(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> { throw new AssertionError("Unexpected service call: " + method.getName()); }));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
}
