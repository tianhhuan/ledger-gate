package io.adminplatform.persistence;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.PageQuery;
import io.adminplatform.runtime.Utc;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class Sql {
    private static final Pattern CAMEL = Pattern.compile("_([a-z])");
    private static final Set<String> BOOLEAN = Set.of("enabled", "is_super_admin", "visible", "keep_alive", "is_public");

    private Sql() {}

    static Future<RowSet<Row>> query(SqlClient conn, String sql, Object... args) {
        return conn.preparedQuery(sql).execute(Tuple.from(args));
    }

    static Future<Row> one(SqlClient conn, String sql, Object... args) {
        return query(conn, sql, args).map(rows -> rows.iterator().hasNext() ? rows.iterator().next() : null);
    }

    static Future<Row> required(SqlClient conn, String sql, Object... args) {
        return one(conn, sql, args).map(row -> {
            if (row == null) throw ApiException.missing();
            return row;
        });
    }

    static Object id(String id) { return id == null ? null : new BigDecimal(id); }

    static LocalDateTime utc(String value) { return LocalDateTime.ofInstant(Instant.parse(value), ZoneOffset.UTC); }
    static String text(Row row, String key) {
        Object value = row.getValue(key);
        return value == null ? null : value.toString();
    }

    static JsonObject json(Row row, String fields) {
        var result = new JsonObject();
        for (String column : fields.split(",")) {
            Object val = row.getValue(column);
            if (val instanceof LocalDateTime time) val = Utc.format(time.toInstant(ZoneOffset.UTC));
            else if (BOOLEAN.contains(column)) val = row.getBoolean(column);
            else if (column.equals("id") || column.endsWith("_id") && !column.equals("request_id")
                    || column.endsWith("_by")) val = text(row, column);
            else if (val instanceof Number number) val = number.longValue();
            result.put(CAMEL.matcher(column).replaceAll(match -> match.group(1).toUpperCase(java.util.Locale.ROOT)), val);
        }
        return result;
    }

    static JsonObject pick(JsonObject row, String fields) {
        var result = new JsonObject();
        for (String field : fields.split(",")) result.put(field, row.getValue(field));
        return result;
    }

    static String marks(int count) { return String.join(",", java.util.Collections.nCopies(count, "?")); }
    static String column(String camel) { return camel.replaceAll("([A-Z])", "_$1").toLowerCase(java.util.Locale.ROOT); }

    static Future<String> insert(SqlClient conn, String table, JsonObject values) {
        var names = values.fieldNames().stream().map(Sql::column).toList();
        return query(conn, "INSERT INTO " + table + " (" + String.join(",", names) + ") VALUES (" + marks(names.size()) + ")",
                parameters(values)).map(result -> Long.toUnsignedString(result.property(MySQLClient.LAST_INSERTED_ID)));
    }

    static Future<Void> update(SqlClient conn, String table, String id, JsonObject values) {
        var names = values.fieldNames().stream().map(key -> column(key) + "=?").toList();
        Object[] args = Arrays.copyOf(parameters(values), names.size() + 1);
        args[names.size()] = id(id);
        return query(conn, "UPDATE " + table + " SET " + String.join(",", names) + " WHERE id=?", args).mapEmpty();
    }

    private static Object[] parameters(JsonObject values) {
        return values.fieldNames().stream().map(key -> key.endsWith("Id") && !key.equals("requestId")
                && !key.equals("targetId") || key.equals("createdBy") || key.equals("updatedBy")
                ? id(values.getString(key)) : values.getValue(key)).toArray();
    }

    static String order(PageQuery page, String defaults, String allowed, String stable) {
        var names = new ArrayList<>(List.of((page.sort() == null ? defaults : page.sort()).split(",")));
        if (!names.contains(stable) && !names.contains("-" + stable)) names.add(stable);
        var columns = Set.of(allowed.split(","));
        return names.stream().map(field -> {
            boolean desc = field.startsWith("-");
            String name = desc ? field.substring(1) : field;
            if (!columns.contains(name)) throw ApiException.invalid("sort", "Unsupported sort field " + name);
            return name + (desc ? " DESC" : " ASC");
        }).collect(Collectors.joining(","));
    }

    static final class Filter {
        private final List<String> clauses = new ArrayList<>();
        private final List<Object> params = new ArrayList<>();

        Filter add(String sql, Object... values) {
            clauses.add("(" + sql + ")");
            params.addAll(Arrays.asList(values));
            return this;
        }

        Filter eq(String column, Object value) {
            return value == null ? this : add(column + "=?", value);
        }

        Filter in(String column, Collection<?> values) {
            return values.isEmpty() ? add("FALSE") : add(column + " IN (" + marks(values.size()) + ")", values.toArray());
        }

        Filter ids(String column, Collection<String> ids) {
            return in(column, ids.stream().map(Sql::id).toList());
        }

        Filter keyword(String value, String... columns) {
            if (value == null) return this;
            String pattern = "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            return add(String.join(" OR ", Arrays.stream(columns).map(c -> c + " LIKE ? ESCAPE '!'").toList()),
                    java.util.Collections.nCopies(columns.length, pattern).toArray());
        }

        // Case-insensitive, accent-sensitive substring match for action operationIds, with
        // LIKE metacharacters escaped. The explicit collation is applied only to this comparison;
        // it is not a claim of general Unicode equivalence with JS toLowerCase().includes().
        Filter contains(String column, String value) {
            if (value == null) return this;
            String pattern = "%" + value.toLowerCase(java.util.Locale.ROOT).replace("!", "!!")
                    .replace("%", "!%").replace("_", "!_") + "%";
            return add("LOWER(" + column + ") COLLATE utf8mb4_0900_as_cs LIKE ? COLLATE utf8mb4_0900_as_cs ESCAPE '!'", pattern);
        }

        String where() { return clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses); }
        Object[] args() { return params.toArray(); }

        Object[] pageArgs(PageQuery page) {
            var args = new ArrayList<>(params);
            args.add(page.pageSize());
            args.add(page.offset());
            return args.toArray();
        }
    }

    static Future<Long> count(SqlClient conn, String table, Filter filter) {
        return one(conn, "SELECT COUNT(*) AS total FROM " + table + filter.where(), filter.args())
                .map(row -> row.getLong("total"));
    }

    static Future<RowSet<Row>> pageRows(SqlClient conn, String table, Filter filter, PageQuery page,
                                       String defaults, String allowed) {
        String order = order(page, defaults, allowed, "id");
        var sqlOrder = Arrays.stream(order.split(",")).map(item -> {
            int space = item.indexOf(' ');
            return column(item.substring(0, space)) + item.substring(space);
        }).collect(Collectors.joining(","));
        return query(conn, "SELECT * FROM " + table + filter.where() + " ORDER BY " + sqlOrder + " LIMIT ? OFFSET ?",
                filter.pageArgs(page));
    }

    static Future<JsonObject> page(SqlClient conn, String table, Filter filter, PageQuery page,
                                   String defaults, String allowed, Function<Row, JsonObject> mapper) {
        return count(conn, table, filter).compose(total -> pageRows(conn, table, filter, page, defaults, allowed)
                .map(rows -> page.result(map(rows, mapper), total)));
    }

    static <T> List<T> map(RowSet<Row> rows, Function<Row, T> mapper) {
        var result = new ArrayList<T>(rows.size());
        rows.forEach(row -> result.add(mapper.apply(row)));
        return result;
    }

    static Future<Void> replaceLinks(SqlClient conn, String table, String sourceColumn, String targetColumn,
                                     String source, Collection<String> targets) {
        return query(conn, "DELETE FROM " + table + " WHERE " + sourceColumn + "=?", id(source)).compose(ignored -> {
            if (targets.isEmpty()) return Future.succeededFuture();
            return conn.preparedQuery("INSERT INTO " + table + " (" + sourceColumn + "," + targetColumn + ") VALUES (?,?)")
                    .executeBatch(targets.stream().map(target -> Tuple.of(id(source), id(target))).toList()).mapEmpty();
        });
    }

    static Future<Void> requireIds(SqlClient conn, String table, Collection<String> ids, String field) {
        if (ids.isEmpty()) return Future.succeededFuture();
        var filter = new Filter().ids("id", ids);
        return count(conn, table, filter).map(count -> {
            if (count != ids.size()) throw ApiException.invalid(field, "Contains nonexistent IDs");
            return null;
        });
    }
}
