package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.redis.client.Response;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class GwSpendCacheRehydrator {
    private static final DateTimeFormatter CYCLE = DateTimeFormatter.ofPattern("uuuuMM", Locale.ROOT);
    private static final String MONTH_TTL_SECONDS = "3888000";

    private final Pool pool;
    private final Redis redis;
    private final String prefix;
    private final GwLedgerBridge bridge;

    public GwSpendCacheRehydrator(Pool pool, Redis redis, String prefix, GwLedgerBridge bridge) {
        this.pool = pool;
        this.redis = redis;
        this.prefix = prefix == null ? "" : prefix;
        this.bridge = bridge;
    }

    Future<Void> rehydrateStartup(YearMonth month) {
        LocalDateTime start = month.atDay(1).atStartOfDay();
        LocalDateTime end = month.plusMonths(1).atDay(1).atStartOfDay();
        String cycle = month.format(CYCLE);

        return pool.preparedQuery(
                "SELECT virtual_key_id, CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS s FROM (" +
                        "SELECT virtual_key_id, billed_nano_usd FROM gw_usage_log WHERE created_at >= ? AND created_at < ? " +
                        "UNION ALL " +
                        "SELECT virtual_key_id, billed_nano_usd FROM gw_media_job WHERE created_at >= ? AND created_at < ? AND billed_nano_usd > 0" +
                        ") t GROUP BY virtual_key_id")
                .execute(Tuple.of(start, end, start, end))
                .compose(rows -> setMissing(rows, "virtual_key_id",
                        id -> prefix + "gw:spend:key:" + id + ":" + cycle, MONTH_TTL_SECONDS))
                .compose(ignored -> pool.preparedQuery(
                        "SELECT virtual_key_id, CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS s FROM (" +
                                "SELECT virtual_key_id, billed_nano_usd FROM gw_usage_log " +
                                "UNION ALL " +
                                "SELECT virtual_key_id, billed_nano_usd FROM gw_media_job WHERE billed_nano_usd > 0" +
                                ") t GROUP BY virtual_key_id")
                        .execute()
                        .compose(rows -> setMissing(rows, "virtual_key_id",
                                id -> prefix + "gw:spend:key:" + id + ":total", null)))
                .compose(ignored -> pool.preparedQuery(
                        "SELECT dept_id, CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS s FROM (" +
                                "SELECT dept_id, billed_nano_usd FROM gw_usage_log WHERE created_at >= ? AND created_at < ? " +
                                "UNION ALL " +
                                "SELECT dept_id, billed_nano_usd FROM gw_media_job WHERE created_at >= ? AND created_at < ? AND billed_nano_usd > 0" +
                                ") t GROUP BY dept_id")
                        .execute(Tuple.of(start, end, start, end))
                        .compose(rows -> setMissing(rows, "dept_id",
                                id -> prefix + "gw:spend:dept:" + id + ":" + cycle, MONTH_TTL_SECONDS)));
    }

    Future<KeySpend> ensureKeySpend(long keyId, YearMonth month) {
        return ensureKeySpend(pool, keyId, month);
    }

    public Future<Map<Long, KeySpend>> ensureKeySpends(List<Long> keyIds, YearMonth month) {
        if (keyIds.isEmpty()) return Future.succeededFuture(Map.of());
        List<Long> uniqueIds = keyIds.stream().distinct().toList();
        String cycle = month.format(CYCLE);
        Request mget = Request.cmd(Command.MGET);
        for (Long keyId : uniqueIds) {
            mget.arg(keyMonthKey(keyId, cycle)).arg(keyTotalKey(keyId));
        }
        return redis.send(mget).compose(resp -> {
            var resolved = new HashMap<Long, KeySpend>(uniqueIds.size());
            var missingIds = new ArrayList<Long>();
            var needMonth = new ArrayList<Long>();
            var needTotal = new ArrayList<Long>();
            for (int i = 0; i < uniqueIds.size(); i++) {
                Long keyId = uniqueIds.get(i);
                Response m = resp.get(i * 2);
                Response t = resp.get(i * 2 + 1);
                if (m != null && t != null) {
                    resolved.put(keyId, new KeySpend(counter(m), counter(t)));
                } else {
                    missingIds.add(keyId);
                    if (m == null) needMonth.add(keyId);
                    if (t == null) needTotal.add(keyId);
                }
            }
            if (missingIds.isEmpty()) {
                return Future.succeededFuture(Map.copyOf(resolved));
            }
            LocalDateTime start = month.atDay(1).atStartOfDay();
            LocalDateTime end = month.plusMonths(1).atDay(1).atStartOfDay();
            String marks = String.join(",", Collections.nCopies(missingIds.size(), "?"));
            var params = new ArrayList<Object>(2 + missingIds.size() * 2);
            params.add(start);
            params.add(end);
            params.addAll(missingIds);
            params.addAll(missingIds);
            return pool.preparedQuery("""
                    SELECT virtual_key_id,
                      CAST(COALESCE(SUM(CASE WHEN created_at >= ? AND created_at < ? THEN billed_nano_usd ELSE 0 END), 0) AS CHAR) AS month_sum,
                      CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS total_sum
                    FROM (
                      SELECT virtual_key_id, created_at, billed_nano_usd FROM gw_usage_log WHERE virtual_key_id IN (""" + marks + """
                    )
                      UNION ALL
                      SELECT virtual_key_id, created_at, billed_nano_usd FROM gw_media_job WHERE virtual_key_id IN (""" + marks + """
                    ) AND billed_nano_usd > 0
                    ) t GROUP BY virtual_key_id
                    """).execute(Tuple.from(params)).compose(rows -> {
                var monthSums = new HashMap<Long, String>(missingIds.size());
                var totalSums = new HashMap<Long, String>(missingIds.size());
                for (Row row : rows) {
                    long id = row.getLong("virtual_key_id");
                    monthSums.put(id, row.getString("month_sum"));
                    totalSums.put(id, row.getString("total_sum"));
                }
                List<Future<?>> writes = new ArrayList<>(needMonth.size() + needTotal.size());
                for (Long id : needMonth) {
                    writes.add(setNx(keyMonthKey(id, cycle), monthSums.getOrDefault(id, "0"), MONTH_TTL_SECONDS));
                }
                for (Long id : needTotal) {
                    writes.add(setNx(keyTotalKey(id), totalSums.getOrDefault(id, "0"), null));
                }
                return Future.all(writes).compose(ignored -> {
                    Request latestCmd = Request.cmd(Command.MGET);
                    for (Long id : missingIds) {
                        latestCmd.arg(keyMonthKey(id, cycle)).arg(keyTotalKey(id));
                    }
                    return redis.send(latestCmd).map(latest -> {
                        for (int i = 0; i < missingIds.size(); i++) {
                            Long id = missingIds.get(i);
                            Response lm = latest.get(i * 2);
                            Response lt = latest.get(i * 2 + 1);
                            resolved.put(id, new KeySpend(
                                    lm == null ? monthSums.getOrDefault(id, "0") : counter(lm),
                                    lt == null ? totalSums.getOrDefault(id, "0") : counter(lt)));
                        }
                        return Map.copyOf(resolved);
                    });
                });
            });
        });
    }

    private String keyMonthKey(long keyId, String cycle) {
        return prefix + "gw:spend:key:" + keyId + ":" + cycle;
    }

    private String keyTotalKey(long keyId) {
        return prefix + "gw:spend:key:" + keyId + ":total";
    }

    Future<KeySpend> ensureKeySpend(SqlClient db, long keyId, YearMonth month) {
        String monthKey = prefix + "gw:spend:key:" + keyId + ":" + month.format(CYCLE);
        String totalKey = prefix + "gw:spend:key:" + keyId + ":total";
        return redis.send(Request.cmd(Command.MGET).arg(monthKey).arg(totalKey)).compose(resp -> {
            Response m = resp.get(0);
            Response t = resp.get(1);
            if (m != null && t != null) {
                return Future.succeededFuture(new KeySpend(counter(m), counter(t)));
            }
            LocalDateTime start = month.atDay(1).atStartOfDay();
            LocalDateTime end = month.plusMonths(1).atDay(1).atStartOfDay();
            return db.preparedQuery("""
                    SELECT
                      CAST(COALESCE(SUM(CASE WHEN created_at >= ? AND created_at < ? THEN billed_nano_usd ELSE 0 END), 0) AS CHAR) AS month_sum,
                      CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS total_sum
                    FROM (
                      SELECT created_at, billed_nano_usd FROM gw_usage_log WHERE virtual_key_id = ?
                      UNION ALL
                      SELECT created_at, billed_nano_usd FROM gw_media_job WHERE virtual_key_id = ? AND billed_nano_usd > 0
                    ) t
                    """).execute(Tuple.of(start, end, keyId, keyId)).compose(rows -> {
                Row row = rows.iterator().next();
                String monthSum = row.getString("month_sum");
                String totalSum = row.getString("total_sum");
                List<Future<?>> writes = new ArrayList<>(2);
                if (m == null) writes.add(setNx(monthKey, monthSum, MONTH_TTL_SECONDS));
                if (t == null) writes.add(setNx(totalKey, totalSum, null));
                return Future.all(writes).compose(ignored ->
                        redis.send(Request.cmd(Command.MGET).arg(monthKey).arg(totalKey))
                                .map(latest -> new KeySpend(
                                        latest.get(0) == null ? monthSum : counter(latest.get(0)),
                                        latest.get(1) == null ? totalSum : counter(latest.get(1)))));
            });
        });
    }

    Future<Void> ensureForPreflight(long keyId, long deptId, YearMonth month) {
        String cycle = month.format(CYCLE);
        String deptSpendKey = prefix + "gw:spend:dept:" + deptId + ":" + cycle;
        String deptFrozenKey = prefix + "gw:frozen:dept:" + deptId + ":" + cycle;
        Future<Void> keyFuture = ensureKeySpend(keyId, month).mapEmpty();
        Future<Void> deptFuture = redis.send(Request.cmd(Command.MGET).arg(deptSpendKey).arg(deptFrozenKey)).compose(resp -> {
            List<Future<?>> tasks = new ArrayList<>(2);
            if (resp.get(0) == null) {
                LocalDateTime start = month.atDay(1).atStartOfDay();
                LocalDateTime end = month.plusMonths(1).atDay(1).atStartOfDay();
                tasks.add(pool.preparedQuery(
                        "SELECT CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS s FROM (" +
                                "SELECT billed_nano_usd FROM gw_usage_log WHERE dept_id = ? AND created_at >= ? AND created_at < ? " +
                                "UNION ALL " +
                                "SELECT billed_nano_usd FROM gw_media_job WHERE dept_id = ? AND created_at >= ? AND created_at < ? AND billed_nano_usd > 0" +
                                ") t")
                        .execute(Tuple.of(deptId, start, end, deptId, start, end))
                        .compose(rows -> setNx(deptSpendKey, rows.iterator().next().getString("s"), MONTH_TTL_SECONDS)));
            }
            if (resp.get(1) == null) {
                if (bridge == null) {
                    tasks.add(setNx(deptFrozenKey, "0", MONTH_TTL_SECONDS));
                } else {
                    tasks.add(bridge.deptBudget(deptId, month)
                            .compose(account -> setNx(deptFrozenKey, Long.toString(Math.max(0L, account.frozen())), MONTH_TTL_SECONDS)));
                }
            }
            return tasks.isEmpty() ? Future.succeededFuture() : Future.all(tasks).mapEmpty();
        });
        return Future.all(keyFuture, deptFuture).mapEmpty();
    }

    private Future<Void> setMissing(Iterable<Row> rows, String idCol, java.util.function.LongFunction<String> keyFn, String ttlSeconds) {
        List<Future<?>> writes = new ArrayList<>();
        for (Row row : rows) {
            long id = row.getLong(idCol);
            String sum = row.getString("s");
            writes.add(setNx(keyFn.apply(id), sum, ttlSeconds));
        }
        return writes.isEmpty() ? Future.succeededFuture() : Future.all(writes).mapEmpty();
    }

    private Future<Void> setNx(String key, String value, String ttlSeconds) {
        Request cmd = Request.cmd(Command.SET).arg(key).arg(value == null ? "0" : value);
        if (ttlSeconds != null) cmd.arg("EX").arg(ttlSeconds);
        cmd.arg("NX");
        return redis.send(cmd).mapEmpty();
    }

    private static String counter(Response response) {
        if (response == null) return "0";
        String value = response.toString();
        if (!value.matches("[0-9]+")) throw new IllegalStateException("Invalid gateway usage counter");
        return new BigInteger(value).toString();
    }

    public record KeySpend(String currentMonthUsedNanoUsd, String totalUsedNanoUsd) {}
}
