package io.adminplatform.persistence;

import io.adminplatform.api.ExtensionContext;
import io.adminplatform.api.OutboxEvent;
import io.adminplatform.api.OutboxHandler;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single-node periodic poller that claims outbox batches in short transactions and invokes topic
 * {@link OutboxHandler} instances outside any database transaction.
 */
public final class OutboxDispatcher {
    public static final long DEFAULT_POLL_INTERVAL_MS = 1_000L;
    public static final int DEFAULT_BATCH_SIZE = 10;
    public static final int MAX_BATCH_SIZE = 100;
    public static final Duration DEFAULT_LEASE = Duration.ofSeconds(60);
    public static final Duration DEFAULT_HANDLER_TIMEOUT = Duration.ofSeconds(10);
    private static final long BASE_BACKOFF_SECONDS = 5L;
    private static final long MAX_BACKOFF_SECONDS = 1_800L;
    private static final double BACKOFF_JITTER_RATIO = 0.15;
    private static final long MIN_BACKOFF_MILLIS = 1_000L;
    private static final Logger LOG = LoggerFactory.getLogger(OutboxDispatcher.class);

    private final Vertx vertx;
    private final OutboxStore store;
    private final Map<String, OutboxHandler> handlers;
    private final long pollIntervalMs;
    private final int batchSize;
    private final Duration lease;
    private final Duration handlerTimeout;
    private final String lockOwner;
    private final LongSupplier nanoTimeSource;
    private final DoubleSupplier jitterSource;
    private final AtomicBoolean polling = new AtomicBoolean(false);

    private Long timerId;
    private Promise<Void> inFlightBatch;
    private volatile boolean stopped;

    public OutboxDispatcher(Vertx vertx, OutboxRepository repository, Map<String, OutboxHandler> handlers) {
        this(vertx, repository, handlers, DEFAULT_POLL_INTERVAL_MS, DEFAULT_BATCH_SIZE, DEFAULT_LEASE, DEFAULT_HANDLER_TIMEOUT);
    }

    public OutboxDispatcher(Vertx vertx, OutboxRepository repository, Map<String, OutboxHandler> handlers,
                            long pollIntervalMs, int batchSize, Duration lease) {
        this(vertx, repository, handlers, pollIntervalMs, batchSize, lease, DEFAULT_HANDLER_TIMEOUT);
    }

    public OutboxDispatcher(Vertx vertx, OutboxRepository repository, Map<String, OutboxHandler> handlers,
                            long pollIntervalMs, int batchSize, Duration lease, Duration handlerTimeout) {
        this(vertx, (OutboxStore) Objects.requireNonNull(repository, "repository"), handlers,
                pollIntervalMs, batchSize, lease, handlerTimeout, defaultLockOwner(),
                System::nanoTime, () -> ThreadLocalRandom.current().nextDouble());
    }

    OutboxDispatcher(Vertx vertx, OutboxStore store, Map<String, OutboxHandler> handlers,
                     long pollIntervalMs, int batchSize, Duration lease, Duration handlerTimeout,
                     String lockOwner, LongSupplier nanoTimeSource, DoubleSupplier jitterSource) {
        this.vertx = Objects.requireNonNull(vertx, "vertx");
        this.store = Objects.requireNonNull(store, "store");
        this.handlers = Map.copyOf(Objects.requireNonNull(handlers, "handlers"));
        if (pollIntervalMs <= 0) {
            throw new IllegalArgumentException("pollIntervalMs must be positive");
        }
        if (batchSize <= 0 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("batchSize must be between 1 and " + MAX_BATCH_SIZE);
        }
        if (lease == null || lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("lease must be positive");
        }
        if (handlerTimeout == null || handlerTimeout.isNegative() || handlerTimeout.isZero()) {
            throw new IllegalArgumentException("handlerTimeout must be positive");
        }
        if (handlerTimeout.compareTo(lease) >= 0) {
            throw new IllegalArgumentException("handlerTimeout must be strictly less than lease");
        }
        if (lockOwner == null || lockOwner.isBlank() || lockOwner.length() > 64 || !isPrintableAscii(lockOwner)) {
            throw new IllegalArgumentException("lockOwner must contain 1 to 64 printable ASCII characters");
        }
        this.pollIntervalMs = pollIntervalMs;
        this.batchSize = batchSize;
        this.lease = lease;
        this.handlerTimeout = handlerTimeout;
        this.lockOwner = lockOwner;
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource");
        this.jitterSource = Objects.requireNonNull(jitterSource, "jitterSource");
    }

    public static OutboxDispatcher fromContext(Vertx vertx, OutboxRepository repository, ExtensionContext context) {
        Objects.requireNonNull(context, "context");
        long pollIntervalMs = positiveSetting(context, "OUTBOX_POLL_INTERVAL_MS", DEFAULT_POLL_INTERVAL_MS);
        int batchSize = Math.toIntExact(positiveSetting(context, "OUTBOX_BATCH_SIZE", DEFAULT_BATCH_SIZE));
        long leaseMs = positiveSetting(context, "OUTBOX_LEASE_MS", DEFAULT_LEASE.toMillis());
        long handlerTimeoutMs = positiveSetting(context, "OUTBOX_HANDLER_TIMEOUT_MS", DEFAULT_HANDLER_TIMEOUT.toMillis());
        return new OutboxDispatcher(vertx, repository, context.outboxHandlers(),
                pollIntervalMs, batchSize, Duration.ofMillis(leaseMs), Duration.ofMillis(handlerTimeoutMs));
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
                .addKeyValue("handlerTimeoutMs", handlerTimeout.toMillis())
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
        Future<Boolean> work;
        try {
            work = store.claimBatch(handlers.keySet(), batchSize, lockOwner, lease)
                    .compose(events -> {
                        long leaseDeadlineNanos = nanoTimeSource.getAsLong() + lease.toNanos();
                        return dispatchBatch(events, leaseDeadlineNanos)
                                .map(aborted -> events.size() == batchSize && !aborted && !stopped);
                    });
        } catch (Throwable failure) {
            work = Future.failedFuture(failure);
        }
        return work.recover(failure -> {
            LOG.atError().setCause(failure).log("Outbox poll cycle failed");
            return Future.succeededFuture(false);
        }).onComplete(result -> {
            boolean drainNext;
            synchronized (this) {
                inFlightBatch = null;
                polling.set(false);
                drainNext = result.succeeded() && Boolean.TRUE.equals(result.result()) && !stopped;
            }
            batchPromise.tryComplete();
            if (drainNext) {
                vertx.runOnContext(ignored -> pollOnce());
            }
        }).mapEmpty();
    }

    private Future<Boolean> dispatchBatch(List<OutboxEvent> events, long leaseDeadlineNanos) {
        if (events.isEmpty()) {
            return Future.succeededFuture(false);
        }
        return dispatchNext(events, 0, leaseDeadlineNanos);
    }

    private Future<Boolean> dispatchNext(List<OutboxEvent> events, int index, long leaseDeadlineNanos) {
        if (index >= events.size()) {
            return Future.succeededFuture(false);
        }
        boolean stopRequested = stopped;
        long remainingNanos = leaseDeadlineNanos - nanoTimeSource.getAsLong();
        boolean leaseBudgetLow = remainingNanos < handlerTimeout.toNanos();
        if (stopRequested || leaseBudgetLow) {
            List<Long> remainingIds = events.subList(index, events.size()).stream()
                    .map(OutboxEvent::id)
                    .toList();
            LOG.atWarn()
                    .addKeyValue("lockOwner", lockOwner)
                    .addKeyValue("reason", stopRequested ? "stopped" : "lease_budget_low")
                    .addKeyValue("remainingCount", remainingIds.size())
                    .addKeyValue("remainingLeaseMs", Duration.ofNanos(Math.max(0L, remainingNanos)).toMillis())
                    .log("Aborting remaining outbox batch and releasing leases");
            return store.releaseLeases(remainingIds, lockOwner)
                    .recover(err -> {
                        LOG.atWarn()
                                .addKeyValue("lockOwner", lockOwner)
                                .addKeyValue("remainingCount", remainingIds.size())
                                .setCause(err)
                                .log("Failed to release remaining outbox leases");
                        return Future.succeededFuture(0);
                    })
                    .map(ignored -> true);
        }
        return dispatchOne(events.get(index))
                .compose(ignored -> dispatchNext(events, index + 1, leaseDeadlineNanos));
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
        Future<Void> guarded = withHandlerTimeout(event, delivered);
        return guarded.compose(
                ignored -> store.markDone(event.id(), lockOwner).map(updated -> {
                    if (!Boolean.TRUE.equals(updated)) {
                        logLeaseLost(event, "markDone");
                    }
                    return (Void) null;
                }).recover(err -> {
                    LOG.atError().addKeyValue("outboxId", event.id()).addKeyValue("topic", event.topic())
                            .setCause(err).log("Failed to mark outbox event DONE");
                    return Future.succeededFuture();
                }),
                cause -> handleFailure(event, cause));
    }

    private Future<Void> withHandlerTimeout(OutboxEvent event, Future<Void> delivered) {
        if (delivered.isComplete()) {
            return delivered;
        }
        Promise<Void> raced = Promise.promise();
        long timeoutTimerId = vertx.setTimer(handlerTimeout.toMillis(), ignored ->
                raced.tryFail(new TimeoutException(
                        "Outbox handler timed out after " + handlerTimeout.toMillis() + " ms for topic " + event.topic())));
        delivered.onComplete(ar -> {
            vertx.cancelTimer(timeoutTimerId);
            if (ar.succeeded()) {
                raced.tryComplete();
            } else {
                raced.tryFail(ar.cause());
            }
        });
        return raced.future();
    }

    private Future<Void> handleFailure(OutboxEvent event, Throwable cause) {
        int nextRetryCount = event.retryCount() + 1;
        boolean dead = nextRetryCount >= event.maxRetries();
        Duration retryDelay = dead ? null : backoffDelay(event.retryCount(), jitterSource.getAsDouble());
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
                    .addKeyValue("retryDelayMs", retryDelay.toMillis())
                    .addKeyValue("traceId", event.traceId())
                    .setCause(cause)
                    .log("Outbox event delivery failed; scheduled retry");
        }
        String action = dead ? "markDead" : "markFailed";
        return store.markFailed(event.id(), lockOwner, error, retryDelay, dead).map(updated -> {
            if (!Boolean.TRUE.equals(updated)) {
                logLeaseLost(event, action);
            }
            return (Void) null;
        }).recover(err -> {
            LOG.atError().addKeyValue("outboxId", event.id()).addKeyValue("topic", event.topic())
                    .setCause(err).log("Failed to update outbox event failure state");
            return Future.succeededFuture();
        });
    }

    private void logLeaseLost(OutboxEvent event, String action) {
        LOG.atWarn()
                .addKeyValue("outboxId", event.id())
                .addKeyValue("topic", event.topic())
                .addKeyValue("bizKey", event.bizKey())
                .addKeyValue("lockOwner", lockOwner)
                .addKeyValue("action", action)
                .log("Outbox event lease was lost before updating state");
    }

    static Duration baseBackoffDelay(int retryCount) {
        int shift = Math.max(0, Math.min(retryCount, 10));
        long seconds = Math.min(BASE_BACKOFF_SECONDS << shift, MAX_BACKOFF_SECONDS);
        return Duration.ofSeconds(seconds);
    }

    static Duration backoffDelay(int retryCount) {
        return backoffDelay(retryCount, ThreadLocalRandom.current().nextDouble());
    }

    static Duration backoffDelay(int retryCount, double jitterSample) {
        double clamped = Math.max(0.0, Math.min(1.0, jitterSample));
        double factor = 1.0 + (clamped * 2.0 - 1.0) * BACKOFF_JITTER_RATIO;
        long baseMillis = baseBackoffDelay(retryCount).toMillis();
        long jitteredMillis = Math.max(MIN_BACKOFF_MILLIS, Math.round(baseMillis * factor));
        return Duration.ofMillis(jitteredMillis);
    }

    private static String errorMessage(Throwable cause) {
        if (cause == null) return "Unknown error";
        String msg = cause.getMessage();
        return msg == null || msg.isBlank() ? cause.getClass().getName() : msg;
    }

    private static String defaultLockOwner() {
        return "node-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static boolean isPrintableAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private static long positiveSetting(ExtensionContext context, String key, long fallback) {
        long value = context.setting(key).map(Long::parseLong).orElse(fallback);
        if (value <= 0) {
            throw new IllegalArgumentException(key + " must be positive");
        }
        return value;
    }
}
