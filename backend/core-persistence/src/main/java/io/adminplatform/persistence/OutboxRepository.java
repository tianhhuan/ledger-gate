package io.adminplatform.persistence;

import io.adminplatform.api.OutboxEvent;
import io.adminplatform.api.OutboxPublishRequest;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.mysqlclient.MySQLException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.SqlResult;
import io.vertx.sqlclient.Tuple;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * MySQL repository for the transactional {@code sys_outbox_event} table.
 */
public final class OutboxRepository implements OutboxStore {
    private static final int MAX_ERROR_CODE_POINTS = 512;
    private static final int MYSQL_DUPLICATE_KEY_ERROR = 1062;
    private static final String OUTBOX_UNIQUE_KEY = "uk_outbox_topic_biz_key";
    private final Pool pool;

    public OutboxRepository(Pool pool) {
        this.pool = Objects.requireNonNull(pool, "pool");
    }

    /** Appends an outbox event on the caller's transaction connection and returns its generated ID. */
    public Future<Long> append(SqlConnection conn, OutboxPublishRequest req) {
        return insertRow(conn, req)
                .map(result -> result.property(MySQLClient.LAST_INSERTED_ID));
    }

    /**
     * Idempotently appends an outbox event on the caller's transaction connection by catching duplicate
     * {@code uk_outbox_topic_biz_key} (MySQL error {@code 1062}) without suppressing other write errors.
     *
     * @return {@code true} if a new row was inserted, {@code false} if {@code (topic, biz_key)} already existed.
     */
    public Future<Boolean> appendIfAbsent(SqlConnection conn, OutboxPublishRequest req) {
        return insertRow(conn, req)
                .map(result -> true)
                .recover(err -> isDuplicateTopicBizKey(err)
                        ? Future.succeededFuture(false)
                        : Future.failedFuture(err));
    }

    private static Future<RowSet<Row>> insertRow(SqlConnection conn, OutboxPublishRequest req) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(req, "req");
        if (req.availableAt() == null) {
            return conn.preparedQuery("""
                    INSERT INTO sys_outbox_event
                        (topic, biz_key, payload, status, retry_count, max_retries, available_at, trace_id, created_at, updated_at)
                    VALUES (?, ?, ?, 'PENDING', 0, ?, UTC_TIMESTAMP(3), ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                    """).execute(Tuple.of(
                    req.topic(), req.bizKey(), req.payload(), req.maxRetries(), req.traceId()));
        }
        return conn.preparedQuery("""
                INSERT INTO sys_outbox_event
                    (topic, biz_key, payload, status, retry_count, max_retries, available_at, trace_id, created_at, updated_at)
                VALUES (?, ?, ?, 'PENDING', 0, ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                """).execute(Tuple.of(
                req.topic(), req.bizKey(), req.payload(), req.maxRetries(),
                utc(req.availableAt()), req.traceId()));
    }

    /**
     * Claims up to {@code batchSize} due pending events in a short transaction using {@code FOR UPDATE SKIP LOCKED},
     * stamps their lease owner/expiration, and commits immediately before returning.
     */
    @Override
    public Future<List<OutboxEvent>> claimBatch(Collection<String> topics, int batchSize, String lockOwner, Duration lease) {
        Objects.requireNonNull(topics, "topics");
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        requireLockOwner(lockOwner);
        if (lease == null || lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("lease must be positive");
        }
        List<String> topicList = topics.stream().filter(t -> t != null && !t.isBlank()).distinct().toList();
        if (topicList.isEmpty()) {
            return Future.succeededFuture(List.of());
        }
        long leaseMicros = Math.multiplyExact(Math.max(1L, lease.toMillis()), 1000L);
        return pool.withConnection(conn -> conn.query("SET TRANSACTION ISOLATION LEVEL READ COMMITTED").execute()
                .compose(ignored -> conn.begin().compose(tx -> {
                    String selectSql = """
                            SELECT id, topic, biz_key, payload, retry_count, max_retries, available_at, trace_id, created_at
                            FROM sys_outbox_event FORCE INDEX (idx_outbox_poll)
                            WHERE status = 'PENDING'
                              AND topic IN (%s)
                              AND available_at <= UTC_TIMESTAMP(3)
                              AND (locked_until IS NULL OR locked_until <= UTC_TIMESTAMP(3))
                            ORDER BY available_at ASC, id ASC
                            LIMIT ?
                            FOR UPDATE SKIP LOCKED
                            """.formatted(Sql.marks(topicList.size()));
                    var selectArgs = new ArrayList<Object>(topicList.size() + 1);
                    selectArgs.addAll(topicList);
                    selectArgs.add(batchSize);
                    return conn.preparedQuery(selectSql).execute(Tuple.from(selectArgs)).compose(rows -> {
                        if (rows.size() == 0) {
                            return tx.commit().map(v -> List.<OutboxEvent>of());
                        }
                        var events = new ArrayList<OutboxEvent>(rows.size());
                        var updateArgs = new ArrayList<Object>(rows.size() + 2);
                        updateArgs.add(leaseMicros);
                        updateArgs.add(lockOwner);
                        for (Row row : rows) {
                            OutboxEvent event = mapEvent(row);
                            events.add(event);
                            updateArgs.add(event.id());
                        }
                        String updateSql = """
                                UPDATE sys_outbox_event
                                SET locked_until = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? MICROSECOND),
                                    lock_owner = ?,
                                    updated_at = UTC_TIMESTAMP(3)
                                WHERE id IN (%s)
                                """.formatted(Sql.marks(events.size()));
                        return conn.preparedQuery(updateSql).execute(Tuple.from(updateArgs))
                                .compose(v -> tx.commit().map(v2 -> List.copyOf(events)));
                    }).recover(err -> tx.rollback().compose(
                            v -> Future.failedFuture(err),
                            rollbackErr -> Future.failedFuture(err)));
                })));
    }

    @Override
    public Future<Boolean> markDone(long id, String lockOwner) {
        requireOwner(id, lockOwner);
        return pool.preparedQuery("""
                UPDATE sys_outbox_event
                SET status = 'DONE',
                    locked_until = NULL,
                    lock_owner = NULL,
                    last_error = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'PENDING' AND lock_owner = ?
                """).execute(Tuple.of(id, lockOwner)).map(result -> result.rowCount() > 0);
    }

    @Override
    public Future<Boolean> markFailed(long id, String lockOwner, String error, Duration retryDelay, boolean dead) {
        requireOwner(id, lockOwner);
        if (!dead && (retryDelay == null || retryDelay.isNegative())) {
            throw new IllegalArgumentException("retryDelay must be non-null and non-negative when retrying");
        }
        String truncatedError = truncateError(error);
        if (dead) {
            return pool.preparedQuery("""
                    UPDATE sys_outbox_event
                    SET status = 'DEAD',
                        retry_count = retry_count + 1,
                        locked_until = NULL,
                        lock_owner = NULL,
                        last_error = ?,
                        updated_at = UTC_TIMESTAMP(3)
                    WHERE id = ? AND status = 'PENDING' AND lock_owner = ?
                    """).execute(Tuple.of(truncatedError, id, lockOwner)).map(result -> result.rowCount() > 0);
        }
        long delayMicros = Math.multiplyExact(retryDelay.toMillis(), 1000L);
        return pool.preparedQuery("""
                UPDATE sys_outbox_event
                SET retry_count = retry_count + 1,
                    available_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL ? MICROSECOND),
                    locked_until = NULL,
                    lock_owner = NULL,
                    last_error = ?,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id = ? AND status = 'PENDING' AND lock_owner = ?
                """).execute(Tuple.of(delayMicros, truncatedError, id, lockOwner)).map(result -> result.rowCount() > 0);
    }

    @Override
    public Future<Integer> releaseLeases(Collection<Long> ids, String lockOwner) {
        Objects.requireNonNull(ids, "ids");
        requireLockOwner(lockOwner);
        if (ids.isEmpty()) {
            return Future.succeededFuture(0);
        }
        var uniqueIds = new LinkedHashSet<Long>(ids.size());
        for (Long id : ids) {
            if (id == null || id <= 0) {
                throw new IllegalArgumentException("each id must be positive");
            }
            uniqueIds.add(id);
        }
        var args = new ArrayList<Object>(uniqueIds.size() + 1);
        args.addAll(uniqueIds);
        args.add(lockOwner);
        String sql = """
                UPDATE sys_outbox_event
                SET locked_until = NULL,
                    lock_owner = NULL,
                    updated_at = UTC_TIMESTAMP(3)
                WHERE id IN (%s) AND status = 'PENDING' AND lock_owner = ?
                """.formatted(Sql.marks(uniqueIds.size()));
        return pool.preparedQuery(sql).execute(Tuple.from(args)).map(SqlResult::rowCount);
    }

    private static OutboxEvent mapEvent(Row row) {
        JsonObject payload = row.getJsonObject("payload");
        if (payload == null && row.getValue("payload") instanceof String raw) {
            payload = new JsonObject(raw);
        }
        return new OutboxEvent(
                row.getLong("id"),
                row.getString("topic"),
                row.getString("biz_key"),
                payload,
                row.getInteger("retry_count"),
                row.getInteger("max_retries"),
                row.getLocalDateTime("available_at").toInstant(ZoneOffset.UTC),
                row.getString("trace_id"),
                row.getLocalDateTime("created_at").toInstant(ZoneOffset.UTC));
    }

    private static void requireOwner(long id, String lockOwner) {
        if (id <= 0) {
            throw new IllegalArgumentException("id must be positive");
        }
        requireLockOwner(lockOwner);
    }

    private static void requireLockOwner(String lockOwner) {
        if (lockOwner == null || lockOwner.isBlank() || lockOwner.length() > 64 || !isPrintableAscii(lockOwner)) {
            throw new IllegalArgumentException("lockOwner must contain 1 to 64 printable ASCII characters");
        }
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

    private static boolean isDuplicateTopicBizKey(Throwable err) {
        for (Throwable current = err; current != null; current = current.getCause()) {
            if (current instanceof MySQLException mysql
                    && mysql.getErrorCode() == MYSQL_DUPLICATE_KEY_ERROR
                    && mysql.getMessage() != null
                    && mysql.getMessage().contains(OUTBOX_UNIQUE_KEY)) {
                return true;
            }
        }
        return false;
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    static String truncateError(String error) {
        if (error == null) return null;
        if (error.codePointCount(0, error.length()) <= MAX_ERROR_CODE_POINTS) {
            return error;
        }
        int endIndex = error.offsetByCodePoints(0, MAX_ERROR_CODE_POINTS);
        return error.substring(0, endIndex);
    }
}
