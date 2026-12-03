package io.ledger.core.internal;

import io.ledger.core.error.LedgerErrorCode;
import io.ledger.core.error.LedgerException;
import io.ledger.core.model.Page;
import io.vertx.core.Future;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.mysqlclient.MySQLException;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.ledger.core.error.LedgerErrorCode.*;

final class LedgerSql {
    private LedgerSql() {}

    static Future<RowSet<Row>> query(SqlClient client, String sql, Object... args) {
        return client.preparedQuery(sql).execute(Tuple.wrap(args));
    }

    static Future<Row> first(SqlClient client, String sql, Object... args) {
        return query(client, sql, args).map(rows -> rows.size() == 0 ? null : rows.iterator().next());
    }

    static <T> List<T> rows(RowSet<Row> rows, Function<Row, T> mapper) {
        var result = new ArrayList<T>(rows.size());
        rows.forEach(row -> result.add(mapper.apply(row)));
        return result;
    }

    static long insertedId(RowSet<Row> result) {
        return result.property(MySQLClient.LAST_INSERTED_ID);
    }

    static boolean duplicate(Throwable cause) {
        return cause instanceof MySQLException sql && sql.getErrorCode() == 1062;
    }

    static String marks(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    static Instant instant(Row row, String column) {
        return row.getLocalDateTime(column).toInstant(ZoneOffset.UTC);
    }

    static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    static LocalDateTime now() {
        return utc(Instant.now());
    }

    static <T> Future<T> checked(Supplier<Future<T>> operation) {
        try {
            return operation.get();
        } catch (LedgerException error) {
            return Future.failedFuture(error);
        }
    }

    static LedgerException error(LedgerErrorCode code, String message) {
        return new LedgerException(code, message);
    }

    static void require(boolean valid, String message) {
        if (!valid) throw error(LEDGER_INVALID_ARGUMENT, message);
    }

    static <T> T required(T value, String field) {
        require(value != null, field + " is required");
        return value;
    }

    static void text(String value, int max, String field) {
        require(value != null && !value.isBlank() && value.codePointCount(0, value.length()) <= max,
                field + " must contain 1 to " + max + " characters");
    }

    static void optional(String value, int max, String field) {
        if (value != null) require(value.codePointCount(0, value.length()) <= max, field + " exceeds " + max + " characters");
    }

    static void positiveId(long value) {
        require(value > 0, "ID must be positive");
    }

    static long add(long left, long right) {
        try {
            return Math.addExact(left, right);
        } catch (ArithmeticException cause) {
            throw error(LEDGER_ARITHMETIC_OVERFLOW, "Ledger amount or version exceeds signed 64-bit range");
        }
    }

    static final class Filter {
        private final List<String> conditions = new ArrayList<>();
        private final List<Object> args = new ArrayList<>();

        Filter equal(String column, Object value) {
            if (value != null) {
                conditions.add(column + " = ?");
                args.add(value instanceof Enum<?> label ? label.name() : value);
            }
            return this;
        }

        Filter where(String condition, Object... values) {
            conditions.add(condition);
            Collections.addAll(args, values);
            return this;
        }

        <T> Future<Page<T>> page(SqlClient client, String from, String columns, String order,
                                int page, int pageSize, Function<Row, T> mapper) {
            require(page >= 1 && pageSize >= 1 && pageSize <= 100, "Expected page >= 1 and pageSize in 1..100");
            String source = " FROM " + from + (conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions));
            var pageArgs = new ArrayList<>(args);
            pageArgs.add(pageSize);
            pageArgs.add((page - 1L) * pageSize);
            return first(client, "SELECT COUNT(*) AS total" + source, args.toArray())
                    .compose(count -> query(client, "SELECT " + columns + source + " ORDER BY " + order + " LIMIT ? OFFSET ?",
                            pageArgs.toArray()).map(result -> new Page<>(rows(result, mapper), count.getLong("total"), page, pageSize)));
        }
    }
}
