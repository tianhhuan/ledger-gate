package io.adminplatform.http;

import io.adminplatform.api.ApiException;
import io.adminplatform.persistence.SchemaBaseline;
import io.adminplatform.security.RedisStore;
import io.vertx.core.Future;
import java.util.concurrent.TimeUnit;

public final class Readiness {
    private final SchemaBaseline schema;
    private final RedisStore redis;
    private volatile boolean ready;

    public Readiness(SchemaBaseline schema, RedisStore redis) {
        this.schema = schema;
        this.redis = redis;
    }

    public Future<Void> verify() {
        return schema.verify().compose(ignored -> redis.ping().recover(failure ->
                        Future.failedFuture("Redis is unavailable")))
                .timeout(5, TimeUnit.SECONDS)
                .andThen(result -> ready = result.succeeded());
    }

    public void require() {
        if (!ready) throw new ApiException(503, "SERVICE_UNAVAILABLE", "Application dependencies are not ready");
    }
}
