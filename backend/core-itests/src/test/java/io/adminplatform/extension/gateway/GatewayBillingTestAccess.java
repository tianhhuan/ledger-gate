package io.adminplatform.extension.gateway;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.AuthCommands.Identity;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.sqlclient.Pool;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class GatewayBillingTestAccess {
    private GatewayBillingTestAccess() {}

    public static long defaultMaxDetailsRows() {
        return GwBilling.DEFAULT_MAX_DETAILS_ROWS;
    }

    public static HttpServer startLimitedDetailsServer(Vertx vertx, Pool pool, long maxDetailsRows) throws Exception {
        GwBilling billing = new GwBilling(pool, null, maxDetailsRows);
        Router router = Router.router(vertx);
        router.get("/limited-details.csv").handler(ctx -> {
            Actor admin = new Actor("1", "admin", "1", true, "1", 0L, true,
                    Set.of("1"), Set.of(), Set.of("1"), Set.of(), Set.of("gw:billing:export"));
            ctx.put("identity", new Identity(admin, "sess-1"));
            ctx.put("parameters", Map.of("month", ctx.queryParam("month").getFirst(), "bom", true));
            billing.detailsCsv(ctx).onFailure(ctx::fail);
        }).failureHandler(ctx -> {
            if (ctx.response().headWritten()) {
                if (!ctx.response().ended()) ctx.response().end();
                return;
            }
            Throwable err = ctx.failure();
            int status = err instanceof ApiException api ? api.status() : 500;
            String code = err instanceof ApiException api ? api.code() : "INTERNAL_ERROR";
            String msg = err == null ? "error" : err.getMessage();
            ctx.response().setStatusCode(status)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject().put("status", status).put("errorCode", code).put("message", msg).encode());
        });
        return vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }
}
