package io.adminplatform.extension.gateway;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.MessageConsumer;
import io.vertx.core.json.JsonObject;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Tuple;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GwUsageIngestionService {
    private static final Logger LOG = LoggerFactory.getLogger(GwUsageIngestionService.class);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final String INSERT_SQL = """
            INSERT IGNORE INTO gw_usage_log
            (request_id,virtual_key_id,owner_user_id,dept_id,project_code,route_id,provider_id,route_type,inbound_protocol,
             upstream_protocol,transcoded,model_code,upstream_model,is_stream,status_code,error_code,
             input_tokens,output_tokens,reasoning_tokens,cache_read_tokens,cache_write_tokens,usage_estimated,
             billed_nano_usd,upstream_cost_nano_usd,ttft_ms,latency_ms,client_ip,created_at,provider_key_id,api_surface,
             audio_duration_ms,input_char_count,trace_id)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """;
    private static final String UPDATE_LAST_USED_SQL =
            "UPDATE gw_virtual_key SET last_used_at = GREATEST(COALESCE(last_used_at, '1970-01-01 00:00:00.000'), ?) WHERE id = ?";

    private final Vertx vertx;
    private final Context ingestionContext;
    private final Pool pool;
    private final Redis redis;
    private final String prefix;
    private final GwLedgerBridge bridge;
    private final int batchSize;
    private final long flushIntervalMs;
    private final int maxQueueSize;
    private final String script;
    private final ArrayDeque<UsageRecordEvent> queue = new ArrayDeque<>();
    private final ArrayDeque<UsageRecordEvent> redisQueue = new ArrayDeque<>();
    private final Set<Future<?>> inFlight = ConcurrentHashMap.newKeySet();
    private MessageConsumer<JsonObject> consumer;
    private long timerId = -1L;
    private long lastFlushAtMs = System.currentTimeMillis();
    private boolean flushing;
    private int redisInFlight;
    private volatile boolean stopped;
    private volatile int sqlQueueSize;
    private volatile int redisQueueSize;

    int sqlQueueSize() { return sqlQueueSize; }
    int redisQueueSize() { return redisQueueSize; }

    GwUsageIngestionService(Vertx vertx, Pool pool, Redis redis, String prefix, GwLedgerBridge bridge,
                            int batchSize, long flushIntervalMs, int maxQueueSize) {
        this.vertx = vertx;
        this.ingestionContext = vertx.getOrCreateContext();
        this.pool = pool;
        this.redis = redis;
        this.prefix = prefix == null ? "" : prefix;
        this.bridge = bridge;
        this.batchSize = Math.max(1, batchSize);
        this.flushIntervalMs = Math.max(10, flushIntervalMs);
        this.maxQueueSize = Math.max(this.batchSize, maxQueueSize);
        try (var source = GwUsageIngestionService.class.getResourceAsStream("/gw-usage-record.lua")) {
            if (source == null) throw new IllegalStateException("Missing gateway usage record script");
            this.script = new String(source.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not load gateway usage record script", failure);
        }
    }

    Future<Void> start() {
        Promise<Void> started = Promise.promise();
        // This consumer and its pending work must outlive the HTTP verticles during shutdown.
        ingestionContext.runOnContext(ignored -> {
            stopped = false;
            consumer = vertx.eventBus().consumer(UsageRecordEvent.ADDRESS, message -> onEvent(UsageRecordEvent.fromJson(message.body())));
            timerId = vertx.setPeriodic(flushIntervalMs, tick -> {
                if (System.currentTimeMillis() - lastFlushAtMs >= flushIntervalMs) triggerFlush(false);
            });
            consumer.completion().onComplete(started);
        });
        return started.future();
    }

    Future<Void> stop() {
        Promise<Void> drained = Promise.promise();
        ingestionContext.runOnContext(ignored -> {
            stopped = true;
            if (timerId != -1L) {
                vertx.cancelTimer(timerId);
                timerId = -1L;
            }
            Future<Void> unregister = consumer == null ? Future.succeededFuture() : consumer.unregister();
            unregister.compose(result -> flushAll()).onComplete(drained);
        });
        return drained.future();
    }

    void onEvent(UsageRecordEvent event) {
        if (stopped || event.virtualKeyId() == null || event.ownerUserId() == null || event.deptId() == null) return;
        enqueueRedis(event);
        boolean shouldFlush;
        synchronized (queue) {
            if (queue.size() >= maxQueueSize) {
                LOG.error("Gateway usage queue full ({}), dropping oldest event {}", maxQueueSize, queue.peek().requestId());
                queue.poll();
            }
            queue.addLast(event);
            sqlQueueSize = queue.size();
            shouldFlush = sqlQueueSize >= batchSize;
        }
        if (shouldFlush) triggerFlush(false);
    }

    private void enqueueRedis(UsageRecordEvent event) {
        synchronized (redisQueue) {
            redisQueue.addLast(event);
            redisQueueSize = redisQueue.size();
        }
        pumpRedis();
    }

    private void pumpRedis() {
        while (true) {
            UsageRecordEvent next;
            synchronized (redisQueue) {
                if (redisInFlight >= 4 || redisQueue.isEmpty()) return;
                redisInFlight++;
                next = redisQueue.pollFirst();
                redisQueueSize = redisQueue.size();
            }
            track(recordRedis(next).onFailure(failure ->
                    LOG.error("Failed to record Redis usage for request {}", next.requestId(), failure))
                    .onComplete(ignored -> {
                        synchronized (redisQueue) {
                            redisInFlight--;
                        }
                        pumpRedis();
                    }));
        }
    }

    Future<Void> recordRedis(UsageRecordEvent event) {
        Instant created = event.createdAt() == null ? Instant.now() : event.createdAt();
        String month = MONTH.format(created);
        long epochMinute = Math.floorDiv(created.getEpochSecond(), 60);
        BigInteger billed = event.billedNanoUsd() == null ? BigInteger.ZERO : event.billedNanoUsd().max(BigInteger.ZERO);
        long tpmTokens = Math.max(0L, event.inputTokens()) + Math.max(0L, event.outputTokens())
                + Math.max(0L, event.reasoningTokens()) + Math.max(0L, event.cacheReadTokens())
                + Math.max(0L, event.cacheWriteTokens());
        return redis.send(Request.cmd(Command.EVAL).arg(script).arg(4)
                .arg(prefix + "gw:spend:key:" + event.virtualKeyId() + ":" + month)
                .arg(prefix + "gw:spend:key:" + event.virtualKeyId() + ":total")
                .arg(prefix + "gw:spend:dept:" + event.deptId() + ":" + month)
                .arg(prefix + "gw:rl:tpm:" + event.virtualKeyId() + ":" + epochMinute)
                .arg(billed.toString())
                .arg(Long.toString(tpmTokens))).mapEmpty();
    }

    Future<Void> flushAll() {
        pumpRedis();
        return triggerFlush(true).compose(ignored -> drainInFlight());
    }

    private Future<Void> drainInFlight() {
        List<Future<?>> pending = List.copyOf(inFlight);
        boolean moreRedis;
        synchronized (redisQueue) { moreRedis = !redisQueue.isEmpty(); }
        if (pending.isEmpty() && !moreRedis) return Future.succeededFuture();
        if (moreRedis) pumpRedis();
        return Future.join(pending).compose(ignored -> drainInFlight());
    }

    private Future<Void> triggerFlush(boolean drainAll) {
        List<UsageRecordEvent> batch;
        synchronized (queue) {
            if (flushing && !drainAll) return Future.succeededFuture();
            if (queue.isEmpty()) return Future.succeededFuture();
            flushing = true;
            lastFlushAtMs = System.currentTimeMillis();
            int count = drainAll ? Math.min(batchSize, queue.size()) : Math.min(batchSize, queue.size());
            batch = new ArrayList<>(count);
            for (int i = 0; i < count; i++) batch.add(queue.pollFirst());
            sqlQueueSize = queue.size();
        }
        Future<Void> work = track(flushBatchWithRetry(batch, true).onComplete(ignored -> {
            boolean more;
            synchronized (queue) {
                flushing = false;
                more = drainAll ? !queue.isEmpty() : queue.size() >= batchSize;
            }
            if (more) triggerFlush(drainAll);
        }));
        return drainAll ? work.compose(ignored -> {
            synchronized (queue) {
                if (queue.isEmpty()) return Future.succeededFuture();
            }
            return triggerFlush(true);
        }) : work;
    }

    private Future<Void> flushBatchWithRetry(List<UsageRecordEvent> batch, boolean allowRetry) {
        return flushBatch(batch).recover(failure -> {
            if (!allowRetry) {
                LOG.error("Gateway usage batch persistence failed permanently for {} items", batch.size(), failure);
                return Future.succeededFuture();
            }
            LOG.warn("Gateway usage batch persistence failed for {} items, retrying once", batch.size(), failure);
            Promise<Void> delayed = Promise.promise();
            // A retry must survive undeploying the HTTP verticles before ingestion is drained.
            ingestionContext.runOnContext(ignored ->
                    vertx.setTimer(200, timer -> flushBatchWithRetry(batch, false).onComplete(delayed)));
            return delayed.future();
        });
    }

    private Future<Void> flushBatch(List<UsageRecordEvent> batch) {
        List<Tuple> insertTuples = new ArrayList<>(batch.size());
        Map<Long, LocalDateTime> lastUsedByKey = new HashMap<>();
        for (UsageRecordEvent event : batch) {
            LocalDateTime created = LocalDateTime.ofInstant(event.createdAt() == null ? Instant.now() : event.createdAt(), ZoneOffset.UTC);
            insertTuples.add(Tuple.from(new Object[]{
                    event.requestId(),
                    event.virtualKeyId(),
                    event.ownerUserId(),
                    event.deptId(),
                    nonNull(event.projectCode(), ""),
                    event.routeId(),
                    event.providerId(),
                    nonNull(event.routeType(), "CHAT"),
                    nonNull(event.inboundProtocol(), "OPENAI"),
                    nonNull(event.upstreamProtocol(), ""),
                    event.transcoded() ? 1 : 0,
                    nonNull(event.modelCode(), ""),
                    nonNull(event.upstreamModel(), ""),
                    event.isStream() ? 1 : 0,
                    event.statusCode(),
                    event.errorCode(),
                    safeInt(event.inputTokens()),
                    safeInt(event.outputTokens()),
                    safeInt(event.reasoningTokens()),
                    safeInt(event.cacheReadTokens()),
                    safeInt(event.cacheWriteTokens()),
                    event.usageEstimated() ? 1 : 0,
                    safeLong(event.billedNanoUsd()),
                    safeLong(event.upstreamCostNanoUsd()),
                    event.ttftMs() == null ? null : safeInt(event.ttftMs()),
                    safeInt(event.latencyMs()),
                    event.clientIp(),
                    created,
                    event.providerKeyId() != null && event.providerKeyId() > 0 ? event.providerKeyId() : null,
                    nonNull(event.apiSurface(), "DEFAULT"),
                    event.audioDurationMs(),
                    event.inputCharCount(),
                    nonNull(event.traceId(), "")
            }));
            lastUsedByKey.merge(event.virtualKeyId(), created, (a, b) -> a.isAfter(b) ? a : b);
        }
        List<Tuple> keyTuples = new ArrayList<>(lastUsedByKey.size());
        lastUsedByKey.forEach((keyId, ts) -> keyTuples.add(Tuple.of(ts, keyId)));

        return pool.preparedQuery(INSERT_SQL).executeBatch(insertTuples)
                .compose(ignored -> keyTuples.isEmpty() ? Future.succeededFuture()
                        : pool.preparedQuery(UPDATE_LAST_USED_SQL).executeBatch(keyTuples).mapEmpty())
                .compose(ignored -> postLedgerBatches(batch));
    }

    private Future<Void> postLedgerBatches(List<UsageRecordEvent> batch) {
        if (bridge == null) return Future.succeededFuture();
        Map<BatchKey, List<UsageRecordEvent>> grouped = new LinkedHashMap<>();
        for (UsageRecordEvent event : batch) {
            boolean billable = (event.billedNanoUsd() != null && event.billedNanoUsd().signum() > 0)
                    || (event.upstreamCostNanoUsd() != null && event.upstreamCostNanoUsd().signum() > 0);
            if (!billable) continue;
            Instant created = event.createdAt() == null ? Instant.now() : event.createdAt();
            YearMonth cycle = YearMonth.from(created.atZone(ZoneOffset.UTC));
            grouped.computeIfAbsent(new BatchKey(cycle, event.deptId()), ignored -> new ArrayList<>()).add(event);
        }
        if (grouped.isEmpty()) return Future.succeededFuture();
        List<Future<?>> futures = new ArrayList<>(grouped.size());
        grouped.forEach((key, items) -> futures.add(bridge.postUsageBatch(pool, key.cycle(), key.deptId(), items)
                .onFailure(failure -> LOG.error("Ledger batch posting failed for cycle={} dept={}", key.cycle(), key.deptId(), failure))));
        return Future.join(futures).mapEmpty();
    }

    private <T> Future<T> track(Future<T> future) {
        inFlight.add(future);
        future.onComplete(ignored -> inFlight.remove(future));
        return future;
    }

    private static String nonNull(String value, String fallback) { return value == null ? fallback : value; }

    private static int safeInt(long value) {
        if (value <= 0L) return 0;
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    private static long safeLong(BigInteger value) {
        if (value == null || value.signum() <= 0) return 0L;
        return value.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0 ? Long.MAX_VALUE : value.longValue();
    }

    private record BatchKey(YearMonth cycle, long deptId) {}
}
