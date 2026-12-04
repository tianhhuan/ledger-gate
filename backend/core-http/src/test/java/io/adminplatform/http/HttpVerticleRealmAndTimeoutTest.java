package io.adminplatform.http;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.AuthCommands.Identity;
import io.adminplatform.api.AuthPrincipal;
import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.RealmAuthenticator;
import io.adminplatform.api.TenantScope;
import io.adminplatform.runtime.AppConfig;
import io.adminplatform.runtime.Events;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class HttpVerticleRealmAndTimeoutTest {
    private Vertx vertx;
    private HttpClient client;
    private Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        client = vertx.createHttpClient();
        tempDir = Files.createTempDirectory("http-verticle-test");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (client != null) await(client.close());
        if (vertx != null) await(vertx.close());
    }

    @Test
    void dispatchesMultipleRealmsCancelsTimeoutsForStreamAndNoTimeoutAndEnforcesDefaultTimeout() throws Exception {
        JsonObject contractDoc = new JsonObject()
                .put("paths", new JsonObject()
                        .put("/api/v1/test/admin-action", new JsonObject().put("post", new JsonObject()
                                .put("operationId", "adminAction")
                                .put("x-extension", true)
                                .put("x-permission", "sys:demo:write")
                                .put("responses", new JsonObject().put("200", new JsonObject()))))
                        .put("/api/v1/mall/order", new JsonObject().put("post", new JsonObject()
                                .put("operationId", "mallOrder")
                                .put("x-extension", true)
                                .put("x-permission", "mall:order:create")
                                .put("security", new JsonArray().add(new JsonObject().put("MallBearerAuth", new JsonArray())))
                                .put("responses", new JsonObject().put("201", new JsonObject()))))
                        .put("/api/v1/mall/no-timeout", new JsonObject().put("get", new JsonObject()
                                .put("operationId", "mallNoTimeout")
                                .put("x-extension", true)
                                .put("x-no-timeout", true)
                                .put("security", new JsonArray().add(new JsonObject().put("MallBearerAuth", new JsonArray())))
                                .put("responses", new JsonObject().put("200", new JsonObject()))))
                        .put("/api/v1/test/sse-stream", new JsonObject().put("get", new JsonObject()
                                .put("operationId", "customSseStream")
                                .put("x-extension", true)
                                .put("security", new JsonArray().add(new JsonObject().put("sseTicket", new JsonArray())))
                                .put("parameters", new JsonArray().add(new JsonObject()
                                        .put("name", "ticket").put("in", "query").put("required", true)
                                        .put("schema", new JsonObject().put("type", "string"))))
                                .put("responses", new JsonObject().put("200", new JsonObject()))))
                        .put("/api/v1/test/normal-slow", new JsonObject().put("get", new JsonObject()
                                .put("operationId", "normalSlow")
                                .put("x-extension", true)
                                .put("security", new JsonArray())
                                .put("responses", new JsonObject().put("200", new JsonObject()))))
                        .put("/api/v1/test/missing-scheme", new JsonObject().put("get", new JsonObject()
                                .put("operationId", "missingScheme")
                                .put("x-extension", true)
                                .put("security", new JsonArray().add(new JsonObject().put("UnregisteredAuth", new JsonArray())))
                                .put("responses", new JsonObject().put("200", new JsonObject())))));

        Contract contract = Contract.fromDocuments(contractDoc, List.of());

        var audits = new CopyOnWriteArrayList<JsonObject>();
        vertx.eventBus().localConsumer(Events.AUDIT, msg -> audits.add((JsonObject) msg.body()));

        var context = new ExtensionContext();
        context.registerAuthenticator(new RealmAuthenticator() {
            @Override public String scheme() { return "bearerAuth"; }
            @Override public Future<AuthPrincipal> authenticate(RoutingContext ctx, String bearerToken) {
                if (!"admin-token".equals(bearerToken)) return Future.failedFuture(ApiException.unauthorized());
                Actor actor = new Actor("10", "root-admin", "1", false, "v1", 1L, false,
                        Set.of("1"), Set.of(), Set.of("1"), Set.of("1"), Set.of("sys:demo:write"));
                return Future.succeededFuture(new Identity(actor, "admin-sess-1"));
            }
        });
        context.registerAuthenticator(new RealmAuthenticator() {
            @Override public String scheme() { return "MallBearerAuth"; }
            @Override public Future<AuthPrincipal> authenticate(RoutingContext ctx, String bearerToken) {
                if ("mall-token".equals(bearerToken)) {
                    return Future.succeededFuture(new MallPrincipal(8801L, "member-8801", "mall-sess-1",
                            TenantScope.singleMerchant(300L, "H5"), Set.of("mall:order:create")));
                }
                if ("mall-readonly-token".equals(bearerToken)) {
                    return Future.succeededFuture(new MallPrincipal(8802L, "member-8802", "mall-sess-2",
                            TenantScope.singleMerchant(300L, "WEAPP"), Set.of()));
                }
                return Future.failedFuture(ApiException.unauthorized());
            }
        });
        context.registerAuthenticator(new RealmAuthenticator() {
            @Override public String scheme() { return "sseTicket"; }
            @Override public Future<AuthPrincipal> authenticate(RoutingContext ctx, String bearerToken) {
                if (!"valid-ticket".equals(bearerToken)) return Future.failedFuture(ApiException.unauthorized());
                return Future.succeededFuture(new MallPrincipal(8803L, "sse-viewer", "sse-sess-1",
                        TenantScope.platform(), Set.of()));
            }
        });

        Map<String, Function<RoutingContext, Future<?>>> handlers = Map.of(
                "adminAction", ctx -> {
                    AuthPrincipal principal = ctx.get("principal");
                    Identity legacy = ctx.get("identity");
                    assertNotNull(principal);
                    assertSame(principal, legacy);
                    assertEquals("admin", principal.realm());
                    return Future.succeededFuture(new JsonObject().put("id", "a1").put("realm", principal.realm()));
                },
                "mallOrder", ctx -> {
                    AuthPrincipal principal = ctx.get("principal");
                    assertNotNull(principal);
                    assertNull(ctx.get("identity"));
                    assertEquals("mall", principal.realm());
                    assertEquals(300L, principal.tenantScope().merchantId());
                    assertEquals("H5", principal.tenantScope().channel());
                    return Future.succeededFuture(new JsonObject().put("id", "m1").put("merchantId", principal.tenantScope().merchantId()));
                },
                "mallNoTimeout", ctx -> {
                    assertNull(ctx.get("timeoutTimerId"));
                    Promise<JsonObject> delayed = Promise.promise();
                    vertx.setTimer(150L, ignored -> delayed.complete(new JsonObject().put("slowOk", true)));
                    return delayed.future();
                },
                "customSseStream", ctx -> {
                    assertNull(ctx.get("timeoutTimerId"));
                    Promise<Void> delayed = Promise.promise();
                    vertx.setTimer(150L, ignored -> {
                        ctx.response().setChunked(true)
                                .putHeader("Content-Type", "text/event-stream")
                                .end(": stream-ok\n\n");
                        delayed.complete();
                    });
                    return delayed.future();
                },
                "normalSlow", ctx -> {
                    assertNotNull(ctx.get("timeoutTimerId"));
                    Promise<JsonObject> neverFast = Promise.promise();
                    vertx.setTimer(400L, ignored -> neverFast.tryComplete(new JsonObject().put("late", true)));
                    return neverFast.future();
                },
                "missingScheme", ctx -> Future.succeededFuture(new JsonObject()));

        var httpConfig = new AppConfig.Http("127.0.0.1", 0, 1, 70L, tempDir, "");
        var verticle = new HttpVerticle(httpConfig, contract, null, new Events(vertx),
                List.of(), handlers, List.of(), context);
        await(vertx.deployVerticle(verticle));

        int port = getAssignedPort(verticle);

        // 1. bearerAuth dispatches to AdminRealm and sets both principal + identity
        var adminResp = send(port, HttpMethod.POST, "/api/v1/test/admin-action", "Bearer admin-token");
        assertEquals(200, adminResp.status());
        assertEquals("admin", adminResp.json().getString("realm"));

        // 2. MallBearerAuth dispatches to Mall realm with non-Identity AuthPrincipal
        var mallResp = send(port, HttpMethod.POST, "/api/v1/mall/order", "Bearer mall-token");
        assertEquals(201, mallResp.status());
        assertEquals(300L, mallResp.json().getLong("merchantId"));

        // 3. Cross-realm token rejected (admin-token cannot authenticate MallBearerAuth route)
        var crossRealm = send(port, HttpMethod.POST, "/api/v1/mall/order", "Bearer admin-token");
        assertEquals(401, crossRealm.status());

        // 4. AuthPrincipal.permits enforces 403 without casting to Identity
        var mallForbidden = send(port, HttpMethod.POST, "/api/v1/mall/order", "Bearer mall-readonly-token");
        assertEquals(403, mallForbidden.status());

        // 5. x-no-timeout route survives > timeoutMs (150ms > 70ms)
        var noTimeoutResp = send(port, HttpMethod.GET, "/api/v1/mall/no-timeout", "Bearer mall-token");
        assertEquals(200, noTimeoutResp.status());
        assertTrue(noTimeoutResp.json().getBoolean("slowOk"));

        // 6. stream route survives > timeoutMs (150ms > 70ms)
        var sseResp = send(port, HttpMethod.GET, "/api/v1/test/sse-stream?ticket=valid-ticket", null);
        assertEquals(200, sseResp.status());
        assertTrue(sseResp.body().contains(": stream-ok"));

        // 7. Normal slow route without x-no-timeout times out with 504
        var timeoutResp = send(port, HttpMethod.GET, "/api/v1/test/normal-slow", null);
        assertEquals(504, timeoutResp.status());
        assertEquals("REQUEST_TIMEOUT", timeoutResp.json().getString("errorCode"));

        // 8. Unmatched route returns 404
        var notFoundResp = send(port, HttpMethod.GET, "/api/v1/test/does-not-exist", null);
        assertEquals(404, notFoundResp.status());

        // 9. Missing authenticator fails with 500
        var missingAuthResp = send(port, HttpMethod.GET, "/api/v1/test/missing-scheme", "Bearer any-token");
        assertEquals(500, missingAuthResp.status());

        // 10. Audit records emitted for both Identity and non-Identity AuthPrincipal
        long deadline = System.currentTimeMillis() + 2000L;
        while (audits.size() < 4 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertTrue(audits.stream().anyMatch(a -> "adminAction".equals(a.getString("action"))
                && "10".equals(a.getString("actorUserId")) && "root-admin".equals(a.getString("actorUsername"))));
        assertTrue(audits.stream().anyMatch(a -> "mallOrder".equals(a.getString("action"))
                && "8801".equals(a.getString("actorUserId")) && "member-8801".equals(a.getString("actorUsername"))
                && "SUCCESS".equals(a.getString("status"))));
    }

    private int getAssignedPort(HttpVerticle verticle) throws Exception {
        var field = HttpVerticle.class.getDeclaredField("server");
        field.setAccessible(true);
        io.vertx.core.http.HttpServer server = (io.vertx.core.http.HttpServer) field.get(verticle);
        return server.actualPort();
    }

    private Response send(int port, HttpMethod method, String path, String authorization) throws Exception {
        return await(client.request(method, port, "127.0.0.1", path).compose(req -> {
            if (authorization != null) req.putHeader("Authorization", authorization);
            return req.send().compose(resp -> resp.body().map(buf ->
                    new Response(resp.statusCode(), buf.toString())));
        }));
    }

    private record Response(int status, String body) {
        JsonObject json() { return new JsonObject(body); }
    }

    private record MallPrincipal(long id, String subjectName, String sessionId, TenantScope tenantScope,
                                 Set<String> permissions) implements AuthPrincipal {
        @Override public String realm() { return "mall"; }
        @Override public boolean permits(String permission) { return permissions.contains(permission); }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
