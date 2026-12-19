package io.adminplatform.persistence;

import io.adminplatform.api.OutboxEvent;
import io.vertx.core.Future;
import java.time.Duration;
import java.util.Collection;
import java.util.List;

/**
 * Internal persistence contract backing {@link OutboxDispatcher} so unit tests can substitute an in-memory store.
 */
interface OutboxStore {
    Future<List<OutboxEvent>> claimBatch(Collection<String> topics, int batchSize, String lockOwner, Duration lease);

    Future<Boolean> markDone(long id, String lockOwner);

    Future<Boolean> markFailed(long id, String lockOwner, String error, Duration retryDelay, boolean dead);

    Future<Integer> releaseLeases(Collection<Long> ids, String lockOwner);
}
