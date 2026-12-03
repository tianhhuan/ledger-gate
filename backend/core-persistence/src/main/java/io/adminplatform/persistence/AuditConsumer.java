package io.adminplatform.persistence;

import io.adminplatform.runtime.Events;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.json.JsonObject;
import org.slf4j.LoggerFactory;

public final class AuditConsumer {
    private final MessageConsumer<JsonObject> consumer;
    private int inFlight;
    private Promise<Void> drained;

    public AuditConsumer(Vertx vertx, AuditLogRepository repository) {
        consumer = vertx.eventBus().localConsumer(Events.AUDIT, message -> {
            synchronized (this) { inFlight++; }
            JsonObject entry = message.body();
            repository.append(entry).onComplete(result -> {
                if (result.failed()) LoggerFactory.getLogger(AuditConsumer.class).atError()
                        .addKeyValue("requestId", entry.getString("requestId")).setCause(result.cause()).log("Audit insert failed");
                finish();
            });
        });
    }

    private synchronized void finish() {
        if (--inFlight == 0 && drained != null) drained.tryComplete();
    }

    public Future<Void> ready() { return consumer.completion(); }

    public Future<Void> close() {
        return consumer.unregister().compose(ignored -> {
            synchronized (this) {
                if (inFlight == 0) return Future.succeededFuture();
                drained = Promise.promise();
                return drained.future();
            }
        });
    }
}
