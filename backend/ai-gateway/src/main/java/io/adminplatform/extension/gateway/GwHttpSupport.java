package io.adminplatform.extension.gateway;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.AuthCommands.Identity;
import io.adminplatform.api.PageQuery;
import io.adminplatform.infra.TraceContext;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.mysqlclient.MySQLException;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class GwHttpSupport {
    static MultiMap forwardRequestContext(RoutingContext ctx, MultiMap headers) {
        return headers.set("X-Request-Id", (String) ctx.get("requestId"))
                .set(TraceContext.HEADER, (String) ctx.get("traceparent"));
    }

    private static final DateTimeFormatter UTC_TIMESTAMP = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    private GwHttpSupport() {}

    static Actor actor(RoutingContext ctx) {
        return ((Identity) ctx.get("identity")).actor();
    }

    static JsonObject body(RoutingContext ctx) {
        return ctx.get("jsonBody");
    }

    static PageQuery page(RoutingContext ctx) {
        Map<String, Object> parameters = ctx.get("parameters");
        return new PageQuery(((Number) parameters.getOrDefault("page", 1)).longValue(),
                ((Number) parameters.getOrDefault("pageSize", 20)).intValue(),
                (String) parameters.get("keyword"), null, parameters);
    }

    static long id(RoutingContext ctx) {
        return id(ctx.pathParam("id"), "id");
    }

    static long id(String value, String field) {
        try {
            long id = Long.parseLong(value);
            if (id > 0) return id;
        } catch (NumberFormatException ignored) {
            // The platform ID schema also accepts the unsigned range.
        }
        throw ApiException.invalid(field, "ID must be a positive signed 64-bit integer");
    }

    static Long amount(JsonObject json, String key) {
        return amount(json, key, key);
    }

    static Long amount(JsonObject json, String key, String field) {
        String value = json.getString(key);
        if (value == null) return null;
        try {
            if (value.matches("[0-9]+")) return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            // The contract validates the syntax separately.
        }
        throw ApiException.invalid(field, "Amount must be a non-negative signed 64-bit integer string");
    }

    static YearMonth month() {
        return YearMonth.now(ZoneOffset.UTC);
    }

    static String stringAmount(Row row, String column) {
        Long amount = row.getLong(column);
        return amount == null ? null : amount.toString();
    }

    static String timestamp(Row row, String column) {
        LocalDateTime value = row.getLocalDateTime(column);
        return value == null ? null : UTC_TIMESTAMP.format(value.toInstant(ZoneOffset.UTC));
    }

    static JsonObject timestamps(Row row, JsonObject json) {
        return json.put("createdAt", timestamp(row, "created_at")).put("updatedAt", timestamp(row, "updated_at"));
    }

    static JsonObject optionalObject(Row row, String column, JsonObject json, String property) {
        JsonObject value = row.getJsonObject(column);
        if (value != null) json.put(property, value);
        return json;
    }

    static Future<RowSet<Row>> sql(SqlClient db, String statement, Object... params) {
        return db.preparedQuery(statement).execute(Tuple.from(params));
    }

    static Future<Row> first(SqlClient db, String statement, Object... params) {
        return sql(db, statement, params).map(rows -> {
            var iterator = rows.iterator();
            return iterator.hasNext() ? iterator.next() : null;
        });
    }

    static Future<Row> requireRow(SqlClient db, String statement, Object... params) {
        return first(db, statement, params).map(row -> {
            if (row == null) throw ApiException.missing();
            return row;
        });
    }

    static Future<Void> deleted(Future<RowSet<Row>> result) {
        return result.map(rows -> {
            if (rows.rowCount() == 0) throw ApiException.missing();
            return null;
        });
    }

    static <T> Future<T> conflict(Throwable failure, int sqlCode, String message) {
        return Future.failedFuture(failure instanceof MySQLException mysql && mysql.getErrorCode() == sqlCode
                ? ApiException.conflict(message) : failure);
    }

    static final class Filter {
        private final List<String> clauses = new ArrayList<>();
        private final List<Object> values = new ArrayList<>();

        Filter where(String clause, Object... args) {
            clauses.add(clause);
            for (Object value : args) values.add(value);
            return this;
        }

        Filter keyword(String clause, String keyword) {
            if (keyword != null) {
                String match = "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
                int count = (int) clause.chars().filter(c -> c == '?').count();
                where(clause, java.util.Collections.nCopies(count, match).toArray());
            }
            return this;
        }

        String whereClause() {
            return clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);
        }

        List<Object> params() {
            return values;
        }

        Tuple tuple() {
            return Tuple.from(values);
        }

        Future<JsonObject> page(SqlClient db, PageQuery page, String table, String order,
                                Function<Row, Future<JsonObject>> mapper) {
            return pageBatch(db, page, table, order, rows -> {
                var items = new ArrayList<Future<JsonObject>>(rows.size());
                for (Row row : rows) items.add(mapper.apply(row));
                return Future.all(items).map(ignored -> items.stream().map(Future::result).toList());
            });
        }

        Future<JsonObject> pageBatch(SqlClient db, PageQuery page, String table, String order,
                                     Function<List<Row>, Future<List<JsonObject>>> batchMapper) {
            String from = " FROM " + table + (clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses));
            var args = new ArrayList<>(values);
            args.add(page.pageSize());
            args.add(page.offset());
            return first(db, "SELECT COUNT(*) AS total" + from, values.toArray()).compose(count -> {
                long total = count.getLong("total");
                if (page.offset() >= total) return Future.succeededFuture(page.result(List.of(), total));
                return sql(db, "SELECT *" + from + " ORDER BY " + order + " LIMIT ? OFFSET ?", args.toArray())
                        .compose(rows -> {
                            var list = new ArrayList<Row>();
                            for (Row row : rows) list.add(row);
                            return batchMapper.apply(list).map(mapped -> page.result(mapped, total));
                        });
            });
        }
    }
}
