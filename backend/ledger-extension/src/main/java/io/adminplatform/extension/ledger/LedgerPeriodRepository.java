package io.adminplatform.extension.ledger;

import io.adminplatform.api.ApiException;
import io.ledger.core.model.Direction;
import io.vertx.core.Future;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.mysqlclient.MySQLException;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.adminplatform.extension.ledger.LedgerPeriodCalculator.*;

final class LedgerPeriodRepository {
    record Period(long id, String ledger, Type type, String key, Window window, String status,
                  int accountCount, long entryCount, boolean balanced, String memo, String actor, Instant closedAt) {}

    record Closed(Period period, List<Total> totals) {}

    record Page(List<Period> items, long total, Map<Long, List<Total>> summaries) {}

    record BalanceQuery(String sql, Tuple args, boolean snapshot) {
        Balance decode(Row row) {
            var side = Direction.valueOf(row.getString("normal_side"));
            BigInteger debit = integer(row, "period_debit");
            BigInteger credit = integer(row, "period_credit");
            var amounts = snapshot
                    ? new Amounts(integer(row, "opening_balance"), debit, credit, integer(row, "closing_balance"))
                    : LedgerPeriodCalculator.amounts(side, integer(row, "opening_debit"), integer(row, "opening_credit"), debit, credit);
            return new Balance(row.getLong("account_id"), row.getString("account_code"), row.getString("account_name"),
                    row.getString("account_type"), side, asset(row), amounts, snapshot ? 0 : row.getLong("entry_count"));
        }

        Future<List<Balance>> read(SqlClient client) {
            return client.preparedQuery(sql).execute(args).map(rows -> {
                var balances = new ArrayList<Balance>(rows.size());
                rows.forEach(row -> balances.add(decode(row)));
                return balances;
            });
        }
    }

    private static final int BATCH_SIZE = 250;
    private static final String BALANCE_ROW_PLACEHOLDERS = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private final Pool pool;

    LedgerPeriodRepository(Pool pool) {
        this.pool = pool;
    }

    Future<Period> find(SqlClient client, String ledger, long id) {
        return query(client, "SELECT * FROM ledger_period WHERE id = ? AND ledger_code = ?", id, ledger)
                .map(rows -> {
                    if (rows.size() == 0) throw ApiException.missing();
                    return period(rows.iterator().next());
                });
    }

    Future<Page> list(String ledger, Type type, long page, int size) {
        String where = " WHERE 1=1";
        var filters = new ArrayList<Object>();
        if (ledger != null) {
            where += " AND ledger_code = ?";
            filters.add(ledger);
        }
        if (type != null) {
            where += " AND period_type = ?";
            filters.add(type.name());
        }
        long offset = Math.min(page - 1, Long.MAX_VALUE / size) * size;
        String filter = where;
        return pool.withTransaction(conn -> query(conn, "SELECT COUNT(*) FROM ledger_period" + filter, filters.toArray())
                .compose(count -> {
                    var args = new ArrayList<>(filters);
                    args.add(size);
                    args.add(offset);
                    return query(conn, "SELECT * FROM ledger_period" + filter + " ORDER BY period_start DESC, id DESC LIMIT ? OFFSET ?",
                            args.toArray()).compose(rows -> {
                        var items = new ArrayList<Period>(rows.size());
                        rows.forEach(row -> items.add(period(row)));
                        return summaries(conn, items.stream().map(Period::id).toList())
                                .map(summaries -> new Page(items, count.iterator().next().getLong(0), summaries));
                    });
                }));
    }

    Future<Period> blockingPeriod(String ledger) {
        return query(pool, """
                SELECT * FROM ledger_period WHERE ledger_code = ? AND status = 'CLOSED'
                AND period_start <= UTC_TIMESTAMP(3) AND period_end > UTC_TIMESTAMP(3)
                ORDER BY period_start DESC, id DESC LIMIT 1
                """, ledger).map(rows -> rows.size() == 0 ? null : period(rows.iterator().next()));
    }

    Future<Closed> close(String ledger, Type type, String key, Window window, String memo, String actor, Instant now) {
        return pool.withTransaction(conn -> query(conn, """
                INSERT INTO ledger_period (ledger_code, period_type, period_key, period_start, period_end, status, memo, closed_by, closed_at)
                VALUES (?, ?, ?, ?, ?, 'CLOSED', ?, ?, ?)
                """, ledger, type.name(), key, utc(window.start()), utc(window.end()), memo, actor, utc(now))
                .recover(cause -> Future.failedFuture(cause instanceof MySQLException mysql && mysql.getErrorCode() == 1062
                        ? ApiException.conflict("Accounting period is already closed") : cause))
                .compose(inserted -> {
                    long id = inserted.property(MySQLClient.LAST_INSERTED_ID);
                    return live(ledger, null, window.start(), window.end()).read(conn).compose(rows -> {
                        var totals = totals(rows);
                        long entryCount = rows.stream().mapToLong(Balance::entryCount).reduce(0, Math::addExact);
                        return saveBalances(conn, id, ledger, rows).compose(ignored -> query(conn, """
                                UPDATE ledger_period SET account_count = ?, entry_count = ?, balanced = ? WHERE id = ?
                                """, rows.size(), entryCount, balanced(totals), id))
                                .map(new Closed(new Period(id, ledger, type, key, window, "CLOSED", rows.size(), entryCount,
                                        balanced(totals), memo, actor, now), totals));
                    });
                }));
    }

    private static Future<Void> saveBalances(SqlClient conn, long id, String ledger, List<Balance> rows) {
        if (rows.isEmpty()) return Future.succeededFuture();
        Future<Void> pending = Future.succeededFuture();
        for (int start = 0; start < rows.size(); start += BATCH_SIZE) {
            var batch = rows.subList(start, Math.min(start + BATCH_SIZE, rows.size()));
            String sql = balanceInsertSql(batch.size());
            Tuple args = balanceInsertArgs(id, ledger, batch);
            pending = pending.compose(ignored -> conn.preparedQuery(sql).execute(args).mapEmpty());
        }
        return pending;
    }

    static String balanceInsertSql(int count) {
        return """
                INSERT INTO ledger_period_balance (period_id, ledger_code, account_id, account_code, account_name,
                    asset_code, account_type, normal_side, opening_balance, period_debit, period_credit, closing_balance)
                VALUES\s""" + String.join(", ", java.util.Collections.nCopies(count, BALANCE_ROW_PLACEHOLDERS));
    }

    static Tuple balanceInsertArgs(long id, String ledger, List<Balance> batch) {
        var values = new ArrayList<Object>(batch.size() * 12);
        for (Balance row : batch) {
            var a = row.amounts();
            values.add(id);
            values.add(ledger);
            values.add(row.accountId());
            values.add(row.accountCode());
            values.add(row.accountName());
            values.add(row.asset().code());
            values.add(row.accountType());
            values.add(row.normalSide().name());
            values.add(new BigDecimal(a.opening()));
            values.add(new BigDecimal(a.debit()));
            values.add(new BigDecimal(a.credit()));
            values.add(new BigDecimal(a.closing()));
        }
        return Tuple.tuple(values);
    }

    static BalanceQuery live(String ledger, String assetCode, Instant from, Instant to) {
        LocalDateTime split = from == null ? utc(Instant.parse("1000-01-01T00:00:00Z")) : boundary(from);
        LocalDateTime end = boundary(to);
        // The ledger/time index covers the aggregation. Accounts with earlier entries remain visible even if backdated.
        String sql = """
                WITH amounts AS (
                    SELECT account_id,
                        SUM(CASE WHEN created_at < ? AND direction = 'DEBIT' THEN amount ELSE 0 END) opening_debit,
                        SUM(CASE WHEN created_at < ? AND direction = 'CREDIT' THEN amount ELSE 0 END) opening_credit,
                        SUM(CASE WHEN created_at >= ? AND direction = 'DEBIT' THEN amount ELSE 0 END) period_debit,
                        SUM(CASE WHEN created_at >= ? AND direction = 'CREDIT' THEN amount ELSE 0 END) period_credit,
                        COUNT(CASE WHEN created_at >= ? THEN 1 END) entry_count
                    FROM ledger_entry FORCE INDEX (idx_ledger_entry_ledger_time)
                    WHERE ledger_code = ? AND created_at < ? GROUP BY account_id
                )
                SELECT a.id account_id, a.account_code, a.name account_name, a.account_type, a.normal_side,
                    a.asset_code, asset.scale, asset.symbol,
                    COALESCE(e.opening_debit, 0) opening_debit, COALESCE(e.opening_credit, 0) opening_credit,
                    COALESCE(e.period_debit, 0) period_debit, COALESCE(e.period_credit, 0) period_credit,
                    COALESCE(e.entry_count, 0) entry_count
                FROM ledger_account a JOIN ledger_asset asset ON asset.asset_code = a.asset_code
                LEFT JOIN amounts e ON e.account_id = a.id
                WHERE a.ledger_code = ? AND (a.created_at < ? OR e.account_id IS NOT NULL)
                """;
        Tuple args = Tuple.wrap(new Object[] {split, split, split, split, split, ledger, end, ledger, end});
        if (assetCode != null) {
            sql += " AND a.asset_code = ?";
            args.addString(assetCode);
        }
        return new BalanceQuery(sql + " ORDER BY a.asset_code, a.account_code", args, false);
    }

    static BalanceQuery snapshot(long id, String assetCode) {
        String sql = """
                SELECT b.*, asset.scale, asset.symbol FROM ledger_period_balance b
                JOIN ledger_asset asset ON asset.asset_code = b.asset_code WHERE b.period_id = ?
                """;
        Tuple args = Tuple.of(id);
        if (assetCode != null) {
            sql += " AND b.asset_code = ?";
            args.addString(assetCode);
        }
        return new BalanceQuery(sql + " ORDER BY b.asset_code, b.account_code", args, true);
    }

    static Future<Map<Long, List<Total>>> summaries(SqlClient client, List<Long> ids) {
        if (ids.isEmpty()) return Future.succeededFuture(Map.of());
        String marks = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        return query(client, """
                SELECT b.period_id, b.asset_code, asset.scale, asset.symbol,
                    SUM(CASE WHEN b.normal_side = 'DEBIT' THEN b.opening_balance ELSE 0 END) opening_debit,
                    SUM(CASE WHEN b.normal_side = 'CREDIT' THEN b.opening_balance ELSE 0 END) opening_credit,
                    SUM(b.period_debit) period_debit, SUM(b.period_credit) period_credit,
                    SUM(CASE WHEN b.normal_side = 'DEBIT' THEN b.closing_balance ELSE 0 END) closing_debit,
                    SUM(CASE WHEN b.normal_side = 'CREDIT' THEN b.closing_balance ELSE 0 END) closing_credit
                FROM ledger_period_balance b JOIN ledger_asset asset ON asset.asset_code = b.asset_code
                WHERE b.period_id IN (%s)
                GROUP BY b.period_id, b.asset_code, asset.scale, asset.symbol ORDER BY b.period_id, b.asset_code
                """.formatted(marks), ids.toArray()).map(rows -> {
            var summaries = new HashMap<Long, List<Total>>();
            for (Row row : rows) {
                summaries.computeIfAbsent(row.getLong("period_id"), ignored -> new ArrayList<>())
                        .add(new Total(asset(row), integer(row, "opening_debit"), integer(row, "opening_credit"),
                                integer(row, "period_debit"), integer(row, "period_credit"), integer(row, "closing_debit"),
                                integer(row, "closing_credit")));
            }
            return summaries;
        });
    }

    private static Asset asset(Row row) {
        return new Asset(row.getString("asset_code"), row.getInteger("scale"), row.getString("symbol"));
    }

    private static Period period(Row row) {
        return new Period(row.getLong("id"), row.getString("ledger_code"), Type.valueOf(row.getString("period_type")),
                row.getString("period_key"), new Window(instant(row, "period_start"), instant(row, "period_end")),
                row.getString("status"), row.getInteger("account_count"), row.getLong("entry_count"), row.getBoolean("balanced"),
                row.getString("memo"), row.getString("closed_by"), instant(row, "closed_at"));
    }

    private static Instant instant(Row row, String column) {
        return row.getLocalDateTime(column).toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }

    private static LocalDateTime boundary(Instant value) {
        Instant millis = value.truncatedTo(ChronoUnit.MILLIS);
        return utc(value.equals(millis) ? millis : millis.plusMillis(1));
    }

    private static BigInteger integer(Row row, String column) {
        return row.getBigDecimal(column).toBigIntegerExact();
    }

    private static Future<RowSet<Row>> query(SqlClient client, String sql, Object... args) {
        return client.preparedQuery(sql).execute(Tuple.tuple(Arrays.asList(args)));
    }
}
