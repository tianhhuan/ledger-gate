package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.core.json.JsonObject;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.LoggerFactory;

public final class GwEpochService {
    public static final String CHANGED = "gw.config.changed";
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(GwEpochService.class);
    private final Vertx vertx;
    private final Redis redis;
    private final String epochKey;
    private final String origin = UUID.randomUUID().toString();
    private Supplier<Future<Void>> localRefresh = Future::succeededFuture;

    GwEpochService(Vertx vertx, Redis redis, String redisPrefix) {
        this.vertx = vertx;
        this.redis = redis;
        this.epochKey = redisPrefix + "gw:epoch";
    }

    Future<String> current() {
        return redis.send(Request.cmd(Command.GET).arg(epochKey))
                .map(response -> response == null ? "0" : response.toString());
    }

    void refreshLocallyWith(Supplier<Future<Void>> localRefresh) {
        this.localRefresh = localRefresh;
    }

    boolean isLocal(JsonObject event) {
        return origin.equals(event.getString("origin"));
    }

    public Future<Long> changed(String reason) {
        return redis.send(Request.cmd(Command.INCR).arg(epochKey)).map(response -> response.toLong())
                .recover(failure -> {
                    LOG.warn("Gateway epoch update failed after {}", reason, failure);
                    return Future.succeededFuture(null);
                }).compose(epoch -> {
                    vertx.eventBus().publish(CHANGED, new JsonObject().put("epoch", epoch)
                            .put("reason", reason).put("origin", origin));
                    return localRefresh.get().recover(failure -> {
                        LOG.warn("Gateway snapshot refresh failed after {}", reason, failure);
                        return Future.succeededFuture();
                    }).map(epoch);
                });
    }
}
