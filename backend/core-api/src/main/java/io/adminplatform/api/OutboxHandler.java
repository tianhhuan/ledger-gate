package io.adminplatform.api;

import io.vertx.core.Future;

/**
 * Asynchronous consumer for a single outbox topic, executed outside database transactions.
 */
@FunctionalInterface
public interface OutboxHandler {
    Future<Void> handle(OutboxEvent event);
}
