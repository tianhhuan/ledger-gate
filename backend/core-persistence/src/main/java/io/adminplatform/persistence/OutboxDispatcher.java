package io.adminplatform.persistence;

import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.OutboxEvent;
import io.adminplatform.api.OutboxHandler;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-node periodic poller that claims outbox batches in short transactions and invokes topic
 * {@link OutboxHandler} instances outside any database transaction.
 */
public final class OutboxDispatcher {
    public static final long DEFAULT_POLL_INTERVAL_MS = 1_000L;
    public static final int DEFAULT_BATCH_SIZE = 20;
    public static final Duration DEFAULT_LEASE = Duration.ofSeconds(30);
    private static final long BASE_BACKOFF_SECONDS = 5L;
    private static final long MAX_BACKOFF_SECONDS = 1_800L;
    private static final Logger LOG = LoggerFactory.getLogger(OutboxDispatcher.class);

    private final Vertx vertx;
    private final OutboxStore store;
    private final Map<String, OutboxHandler> handlers;
    private final long pollIntervalMs;
    private final int batchSize;
    private final Duration lease;
    private final String lockOwner;
    private final Clock clock;
    private final AtomicBoolean polling = new AtomicBoolean(false);

    private Long timerId;
    private Promise<Void> inFlightBatch;
    private boolean stopped;

    public OutboxDispatcher(Vertx vertx, OutboxRepository repository, Map<String, OutboxHandler> handlers) {
        this(vertx, repository, handlers, DEFAULT_POLL_INTERVAL_MS, DEFAULT_BATCH_SIZE, DEFAULT_LEASE);
    }

    public OutboxDispatcher(Vertx vertx, OutboxRepository repository, Map<String, OutboxHandler> handlers,
                            long pollIntervalMs, int batchSize, Duration lease) {
        this(vertx, (OutboxStore) Objects.requireNonNull(repository, "repository"), handlers,
                pollIntervalMs, batchSize, lease, defaultLockOwner(), Clock.systemUTC());
    }

    OutboxDispatcher(Vertx vertx, OutboxStore store, Map<String, OutboxHandler> handlers,
                     long pollIntervalMs, int batchSize, Duration lease, String lockOwner, Clock clock) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.store = Objects.requireNonNull(store, "store");
        this.handlers = Map.copyOf(Objects.requireNonNull(handlers, "handlers"));
        if (pollIntervalMs <= 0) {
            throw new IllegalArgumentException("pollIntervalMs must be positive");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        if (lease == null || lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("lease must be positive");
        }
        if (lockOwner == null || lockOwner.isBlank() || lockOwner.length() > 64) {
            throw new IllegalArgumentException("lockOwner must contain 1 to 64 characters");
        }
        this.pollIntervalMs = pollIntervalMs;
        this.batchSize = batchSize;
        this.lease = lease;
        this.lockOwner = lockOwner;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public static OutboxDispatcher fromContext(Vertx vertx, OutboxRepository repository, ExtensionContext context) {
        Objects.requireNonNull(context, "context");
        long pollIntervalMs = positiveSetting(context, "OUTBOX_POLL_INTERVAL_MS", DEFAULT_POLL_INTERVAL_MS);
        int batchSize = Math.toIntExact(positiveSetting(context, "OUTBOX_BATCH_SIZE", DEFAULT_BATCH_SIZE));
        long leaseMs = positiveSetting(context, "OUTBOX_LEASE_MS", DEFAULT_LEASE.toMillis());
        return new OutboxDispatcher(vertx, repository, context.outboxHandlers(),
                pollIntervalMs, batchSize, Duration.ofMillis(leaseMs));
    }

    /** Starts periodic polling if at least one outbox handler is registered. */
    public synchronized void start() {
        if (stopped || timerId != null) {
            return;
        }
        if (handlers.isEmpty()) {
            LOG.info("No OutboxHandler registered; skipping outbox polling");
            return;
        }
        timerId = vertx.setPeriodic(pollIntervalMs, ignored -> pollOnce());
        LOG.atInfo()
                .addKeyValue("topics", handlers.keySet())
                .addKeyValue("pollIntervalMs", pollIntervalMs)
                .addKeyValue("batchSize", batchSize)
                .addKeyValue("leaseMs", lease.toMillis())
                .addKeyValue("lockOwner", lockOwner)
                .log("OutboxDispatcher started");
    }

    /** Cancels the periodic poll timer and waits for any currently executing batch to finish. */
    public Future<Void> stop() {
        Promise<Void> active;
        synchronized (this) {
            stopped = true;
            if (timerId != null) {
                vertx.cancelTimer(timerId);
                timerId = null;
            }
            active = inFlightBatch;
        }
        return active == null ? Future.succeededFuture() : active.future();
    }

    synchronized boolean isPollingScheduled() {
        return timerId != null;
    }

    Future<Void> pollOnce() {
        if (handlers.isEmpty()) {
            return Future.succeededFuture();
        }
        if (!polling.compareAndSet(false, true)) {
            return Future.succeededFuture();
        }
        Promise<Void> batchPromise = Promise.promise();
        synchronized (this) {
            if (stopped) {
                polling.set(false);
                return Future.succeededFuture();
            }
            inFlightBatch = batchPromise;
        }
        Future<Void> work;
        try {
            work = store.claimBatch(handlers.keySet(), batchSize, lockOwner, lease)
                    .compose(this::dispatchBatch);
        } catch (Throwable failure) {
            work = Future.failedFuture(failure);
        }
        return work.recover(failure -> {
            LOG.atError().setCause(failure).log("Outbox poll cycle failed");
            return Future.succeededFuture();
        }).onComplete(ignored -> {
            synchronized (this) {
                inFlightBatch = null;
                polling.set(false);
            }
            batchPromise.tryComplete();
        });
    }

    private Future<Void> dispatchBatch(List<OutboxEvent> events) {
        if (events.isEmpty()) {
            return Future.succeededFuture();
        }
        Future<Void> chain = Future.succeededFuture();
        for (OutboxEvent event : events) {
            chain = chain.compose(ignored -> dispatchOne(event));
        }
        return chain;
    }

    private Future<Void> dispatchOne(OutboxEvent event) {
        OutboxHandler handler = handlers.get(event.topic());
        if (handler == null) {
            return handleFailure(event, new IllegalStateException("No OutboxHandler registered for topic: " + event.topic()));
        }
        Future<Void> delivered;
        try {
            Future<Void> result = handler.handle(event);
            delivered = result == null ? Future.succeededFuture() : result;
        } catch (Throwable failure) {
            delivered = Future.failedFuture(failure);
        }
        return delivered.compose(
                ignored -> store.markDone(event.id(), lockOwner).recover(err -> {
                    LOG.atError().addKeyValue("outboxId", event.id()).addKeyValue("topic", event.topic())
                            .setCause(err).log("Failed to mark outbox event DONE");
                    return Future.succeededFuture();
                }),
                cause -> handleFailure(event, cause));
    }

    private Future<Void> handleFailure(OutboxEvent event, Throwable cause) {
        int nextRetryCount = event.retryCount() + 1;
        boolean dead = nextRetryCount >= event.maxRetries();
        Instant nextAvailableAt = dead ? null : clock.instant().plus(backoffDelay(event.retryCount()));
        String error = errorMessage(cause);
        if (dead) {
            LOG.atError()
                    .addKeyValue("outboxId", event.id())
                    .addKeyValue("topic", event.topic())
                    .addKeyValue("bizKey", event.bizKey())
                    .addKeyValue("retryCount", nextRetryCount)
                    .addKeyValue("maxRetries", event.maxRetries())
                    .addKeyValue("traceId", event.traceId())
                    .setCause(cause)
                    .log("Outbox event reached maxRetries and transitioned to DEAD");
        } else {
            LOG.atWarn()
                    .addKeyValue("outboxId", event.id())
                    .addKeyValue("topic", event.topic())
                    .addKeyValue("bizKey", event.bizKey())
                    .addKeyValue("retryCount", nextRetryCount)
                    .addKeyValue("nextAvailableAt", nextAvailableAt)
                    .addKeyValue("traceId", event.traceId())
                    .setCause(cause)
                    .log("Outbox event delivery failed; scheduled retry");
        }
        return store.markFailed(event.id(), lockOwner, error, nextAvailableAt, dead).recover(err -> {
            LOG.atError().addKeyValue("outboxId", event.id()).addKeyValue("topic", event.topic())
                    .setCause(err).log("Failed to update outbox event failure state");
            return Future.succeededFuture();
        });
    }

    static Duration backoffDelay(int retryCount) {
        int shift = Math.max(0, Math.min(retryCount, 10));
        long seconds = Math.min(BASE_BACKOFF_SECONDS << shift, MAX_BACKOFF_SECONDS);
        return Duration.ofSeconds(seconds);
    }

    private static String errorMessage(Throwable cause) {
        if (cause == null) return "Unknown error";
        String msg = cause.getMessage();
        return msg == null || msg.isBlank() ? cause.getClass().getName() : msg;
    }

    private static String defaultLockOwner() {
        return "node-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static long positiveSetting(ExtensionContext context, String key, long fallback) {
        long value = context.setting(key).map(Long::parseLong).orElse(fallback);
        if (value <= 0) {
            throw new IllegalArgumentException(key + " must be positive");
        }
        return value;
    }
}
