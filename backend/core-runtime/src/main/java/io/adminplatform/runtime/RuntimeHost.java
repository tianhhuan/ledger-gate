package io.adminplatform.runtime;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;

public final class RuntimeHost {
    private final Vertx vertx;

    public RuntimeHost(int httpInstances) {
        int eventLoops = Math.max(httpInstances, Math.min(8, Runtime.getRuntime().availableProcessors()));
        vertx = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(eventLoops));
    }

    public Vertx vertx() { return vertx; }
    public Future<Void> close() { return vertx.close(); }
}
