package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.adminplatform.api.PageQuery;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwAnalytics {
    private static final DateTimeFormatter UTC_TS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final DateTimeFormatter BUCKET_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Set<String> FAILURE_CATEGORIES = Set.of(
            "VALIDATION", "AUTHORIZATION", "QUOTA", "RATE_LIMIT", "SAFETY_BLOCK",
            "UPSTREAM_ERROR", "UPSTREAM_TIMEOUT", "CONTENT_UNAVAILABLE", "INTERNAL_ERROR");

    private final Pool pool;

    GwAnalytics(Pool pool) {
        this.pool = pool;
    }

    Future<JsonObject> overview(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        TimeRange range = TimeRange.from(params);
        String routeType = (String) params.get("routeType");
        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            boolean includeCost = scope.kind() == DataScope.ALL;
            Filter filter = baseFilter(scope, range, routeType, null);
            String sql = """
                    SELECT
                      COUNT(*) AS req_count,
                      CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS billed_sum,
                      CAST(COALESCE(SUM(upstream_cost_nano_usd), 0) AS CHAR) AS cost_sum,
                      COALESCE(SUM(cache_read_tokens), 0) AS cache_read_sum,
                      COALESCE(SUM(input_tokens + cache_read_tokens + cache_write_tokens), 0) AS input_total_sum,
                      AVG(ttft_ms) AS avg_ttft,
                      COALESCE(SUM(CASE WHEN transcoded = 1 AND upstream_protocol <> '' THEN 1 ELSE 0 END), 0) AS transcoded_count,
                      COALESCE(SUM(CASE WHEN upstream_protocol <> '' THEN 1 ELSE 0 END), 0) AS upstream_selected_count
                    FROM gw_usage_log
                    """ + filter.whereClause();
            String byTypeSql = """
                    SELECT
                      route_type,
                      COUNT(*) AS req_count,
                      CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS billed_sum,
                      CAST(COALESCE(SUM(upstream_cost_nano_usd), 0) AS CHAR) AS cost_sum,
                      COALESCE(SUM(cache_read_tokens), 0) AS cache_read_sum,
                      COALESCE(SUM(input_tokens + cache_read_tokens + cache_write_tokens), 0) AS input_total_sum,
                      AVG(ttft_ms) AS avg_ttft,
                      COALESCE(SUM(CASE WHEN transcoded = 1 AND upstream_protocol <> '' THEN 1 ELSE 0 END), 0) AS transcoded_count,
                      COALESCE(SUM(CASE WHEN upstream_protocol <> '' THEN 1 ELSE 0 END), 0) AS upstream_selected_count
                    FROM gw_usage_log
                    """ + filter.whereClause() + " GROUP BY route_type ORDER BY route_type ASC";

            Tuple args = filter.tuple();
            return Future.all(
                    pool.preparedQuery(sql).execute(args),
                    pool.preparedQuery(byTypeSql).execute(args)
            ).map(all -> {
                io.vertx.sqlclient.RowSet<Row> totalRows = all.resultAt(0);
                io.vertx.sqlclient.RowSet<Row> groupRows = all.resultAt(1);
                Row total = totalRows.iterator().next();
                JsonObject result = new JsonObject()
                        .put("from", UTC_TS.format(range.from()))
                        .put("to", UTC_TS.format(range.to()));
                putMetrics(result, total, includeCost);
                JsonArray byRouteType = new JsonArray();
                for (Row row : groupRows) {
                    JsonObject item = new JsonObject().put("routeType", row.getString("route_type"));
                    putMetrics(item, row, includeCost);
                    byRouteType.add(item);
                }
                return result.put("byRouteType", byRouteType);
            });
        });
    }

    Future<JsonObject> timeseries(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        TimeRange range = TimeRange.from(params);
        String routeType = (String) params.get("routeType");
        String interval = (String) params.getOrDefault("interval", "HOUR");
        boolean daily = "DAY".equals(interval);
        ChronoUnit unit = daily ? ChronoUnit.DAYS : ChronoUnit.HOURS;
        String dateFormat = daily ? "%Y-%m-%d 00:00:00" : "%Y-%m-%d %H:00:00";

        Instant firstBucket = range.from().truncatedTo(unit);
        List<Instant> buckets = new ArrayList<>();
        Instant cursor = firstBucket;
        while (cursor.isBefore(range.to())) {
            buckets.add(cursor);
            cursor = cursor.plus(1, unit);
            if (buckets.size() > 2000) {
                throw ApiException.invalid("from", "Timeseries range exceeds maximum 2000 buckets");
            }
        }

        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            boolean includeCost = scope.kind() == DataScope.ALL;
            Filter filter = baseFilter(scope, range, routeType, null);
            String sql = "SELECT DATE_FORMAT(created_at, '" + dateFormat + "') AS bucket_key, " +
                    "COUNT(*) AS req_count, " +
                    "CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS billed_sum, " +
                    "CAST(COALESCE(SUM(upstream_cost_nano_usd), 0) AS CHAR) AS cost_sum, " +
                    "COALESCE(SUM(cache_read_tokens), 0) AS cache_read_sum, " +
                    "COALESCE(SUM(input_tokens + cache_read_tokens + cache_write_tokens), 0) AS input_total_sum, " +
                    "AVG(ttft_ms) AS avg_ttft, " +
                    "COALESCE(SUM(CASE WHEN transcoded = 1 AND upstream_protocol <> '' THEN 1 ELSE 0 END), 0) AS transcoded_count, " +
                    "COALESCE(SUM(CASE WHEN upstream_protocol <> '' THEN 1 ELSE 0 END), 0) AS upstream_selected_count " +
                    "FROM gw_usage_log " + filter.whereClause() + " GROUP BY bucket_key ORDER BY bucket_key ASC";
            return pool.preparedQuery(sql).execute(filter.tuple()).map(rows -> {
                Map<String, Row> byKey = new HashMap<>();
                for (Row row : rows) byKey.put(row.getString("bucket_key"), row);
                JsonArray items = new JsonArray();
                for (Instant start : buckets) {
                    Instant end = start.plus(1, unit);
                    String key = BUCKET_FMT.format(LocalDateTime.ofInstant(start, ZoneOffset.UTC));
                    Row row = byKey.get(key);
                    JsonObject point = new JsonObject()
                            .put("bucketStart", UTC_TS.format(start))
                            .put("bucketEnd", UTC_TS.format(end));
                    if (row == null) {
                        point.put("requestCount", 0L)
                                .put("billedNanoUsd", "0")
                                .put("cacheHitRate", 0.0)
                                .putNull("averageTtftMs")
                                .putNull("transcodedRate");
                        if (includeCost) point.put("upstreamCostNanoUsd", "0");
                    } else {
                        putMetrics(point, row, includeCost);
                    }
                    items.add(point);
                }
                return new JsonObject()
                        .put("from", UTC_TS.format(range.from()))
                        .put("to", UTC_TS.format(range.to()))
                        .put("interval", interval)
                        .put("items", items);
            });
        });
    }

    Future<JsonObject> breakdown(RoutingContext ctx) {
        PageQuery page = page(ctx);
        Map<String, Object> params = ctx.get("parameters");
        TimeRange range = TimeRange.from(params);
        String routeType = (String) params.get("routeType");
        String groupBy = (String) params.get("groupBy");
        DimensionSpec spec = DimensionSpec.of(groupBy);

        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            boolean includeCost = scope.kind() == DataScope.ALL;
            Filter filter = baseFilter(scope, range, routeType, "u.");
            String fromClause = "gw_usage_log u " + spec.joinClause() + filter.whereClause();
            String countSql = "SELECT COUNT(DISTINCT " + spec.distinctExpr() + ") AS total FROM " + fromClause;
            String dataSql = "SELECT " + spec.valueExpr() + " AS dim_val, " + spec.labelExpr() + " AS dim_label, " +
                    "COUNT(*) AS req_count, " +
                    "CAST(COALESCE(SUM(u.billed_nano_usd), 0) AS CHAR) AS billed_sum, " +
                    "CAST(COALESCE(SUM(u.upstream_cost_nano_usd), 0) AS CHAR) AS cost_sum, " +
                    "COALESCE(SUM(u.cache_read_tokens), 0) AS cache_read_sum, " +
                    "COALESCE(SUM(u.input_tokens + u.cache_read_tokens + u.cache_write_tokens), 0) AS input_total_sum, " +
                    "AVG(u.ttft_ms) AS avg_ttft, " +
                    "COALESCE(SUM(CASE WHEN u.transcoded = 1 AND u.upstream_protocol <> '' THEN 1 ELSE 0 END), 0) AS transcoded_count, " +
                    "COALESCE(SUM(CASE WHEN u.upstream_protocol <> '' THEN 1 ELSE 0 END), 0) AS upstream_selected_count " +
                    "FROM " + fromClause + " GROUP BY dim_val, dim_label " +
                    "ORDER BY SUM(u.billed_nano_usd) DESC, dim_val ASC LIMIT ? OFFSET ?";

            List<Object> dataArgs = new ArrayList<>(filter.params());
            dataArgs.add(page.pageSize());
            dataArgs.add(page.offset());

            return Future.all(
                    pool.preparedQuery(countSql).execute(filter.tuple()),
                    pool.preparedQuery(dataSql).execute(Tuple.from(dataArgs))
            ).map(all -> {
                io.vertx.sqlclient.RowSet<Row> countRows = all.resultAt(0);
                io.vertx.sqlclient.RowSet<Row> dataRows = all.resultAt(1);
                long total = countRows.iterator().next().getLong("total");
                JsonArray items = new JsonArray();
                for (Row row : dataRows) {
                    String dimVal = row.getString("dim_val");
                    String label = row.getString("dim_label");
                    JsonObject item = new JsonObject()
                            .put("dimensionValue", dimVal)
                            .put("label", label == null || label.isBlank() ? "未指定" : label);
                    putMetrics(item, row, includeCost);
                    items.add(item);
                }
                return new JsonObject()
                        .put("items", items)
                        .put("total", total)
                        .put("page", page.page())
                        .put("pageSize", page.pageSize());
            });
        });
    }

    Future<JsonObject> usageLogs(RoutingContext ctx) {
        PageQuery page = page(ctx);
        Map<String, Object> params = ctx.get("parameters");
        TimeRange range = TimeRange.from(params);

        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            boolean includeCost = scope.kind() == DataScope.ALL;
            Filter filter = baseFilter(scope, range, (String) params.get("routeType"), null);
            if (params.get("inboundProtocol") instanceof String inbound) filter.where("inbound_protocol=?", inbound);
            if (params.get("upstreamProtocol") instanceof String upstream) filter.where("upstream_protocol=?", upstream);
            if (params.get("transcoded") instanceof Boolean transcoded) filter.where("transcoded=?", transcoded ? 1 : 0);
            if (params.get("modelCode") instanceof String model) filter.where("model_code=?", model);
            if (Boolean.TRUE.equals(params.get("failedOnly")))
                filter.where("(status_code >= 400 OR (error_code IS NOT NULL AND error_code <> ''))");
            if (params.get("requestId") instanceof String requestId) filter.where("request_id=?", requestId);
            if (params.get("traceId") instanceof String traceId) filter.where("trace_id=?", traceId);
            if (params.get("statusCode") instanceof Number status) filter.where("status_code=?", status.intValue());
            if (params.get("virtualKeyId") instanceof String keyId) filter.where("virtual_key_id=?", id(keyId, "virtualKeyId"));
            if (params.get("deptId") instanceof String deptId) filter.where("dept_id=?", id(deptId, "deptId"));
            if (params.get("projectCode") instanceof String projectCode) filter.where("project_code=?", projectCode);

            String countSql = "SELECT COUNT(*) AS total FROM gw_usage_log " + filter.whereClause();
            String dataSql = "SELECT * FROM gw_usage_log " + filter.whereClause() + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?";
            List<Object> dataArgs = new ArrayList<>(filter.params());
            dataArgs.add(page.pageSize());
            dataArgs.add(page.offset());

            return Future.all(
                    pool.preparedQuery(countSql).execute(filter.tuple()),
                    pool.preparedQuery(dataSql).execute(Tuple.from(dataArgs))
            ).map(all -> {
                io.vertx.sqlclient.RowSet<Row> countRows = all.resultAt(0);
                io.vertx.sqlclient.RowSet<Row> dataRows = all.resultAt(1);
                long total = countRows.iterator().next().getLong("total");
                JsonArray items = new JsonArray();
                for (Row row : dataRows) items.add(usageLogJson(row, includeCost));
                return new JsonObject()
                        .put("items", items)
                        .put("total", total)
                        .put("page", page.page())
                        .put("pageSize", page.pageSize());
            });
        });
    }

    private static Filter baseFilter(GwScope scope, TimeRange range, String routeType, String alias) {
        String p = alias == null ? "" : alias;
        Filter filter = new Filter();
        if (scope.kind() == DataScope.SELF) filter.where(p + "owner_user_id=?", scope.userId());
        else scope.filterDepartments(filter, p + "dept_id");
        filter.where(p + "created_at >= ?", LocalDateTime.ofInstant(range.from(), ZoneOffset.UTC));
        filter.where(p + "created_at < ?", LocalDateTime.ofInstant(range.to(), ZoneOffset.UTC));
        if (routeType != null) filter.where(p + "route_type=?", routeType);
        return filter;
    }

    private static void putMetrics(JsonObject target, Row row, boolean includeCost) {
        long count = row.getLong("req_count");
        target.put("requestCount", count);
        target.put("billedNanoUsd", new BigInteger(row.getString("billed_sum")).toString());
        if (includeCost) {
            target.put("upstreamCostNanoUsd", new BigInteger(row.getString("cost_sum")).toString());
        }
        long cacheRead = ((Number) row.getValue("cache_read_sum")).longValue();
        long inputTotal = ((Number) row.getValue("input_total_sum")).longValue();
        target.put("cacheHitRate", inputTotal > 0 ? (double) cacheRead / inputTotal : 0.0);

        Object avgTtft = row.getValue("avg_ttft");
        if (avgTtft instanceof Number num) target.put("averageTtftMs", num.doubleValue());
        else target.putNull("averageTtftMs");

        long transcodedCount = ((Number) row.getValue("transcoded_count")).longValue();
        long upstreamCount = ((Number) row.getValue("upstream_selected_count")).longValue();
        if (upstreamCount > 0) target.put("transcodedRate", Math.min(1.0, Math.max(0.0, (double) transcodedCount / upstreamCount)));
        else target.putNull("transcodedRate");
    }

    private static JsonObject usageLogJson(Row row, boolean includeCost) {
        String upstreamProto = row.getString("upstream_protocol");
        Long providerId = row.getLong("provider_id");
        Long providerKeyId = row.getLong("provider_key_id");
        Integer ttft = row.getInteger("ttft_ms");
        String errorCode = row.getString("error_code");
        String failureCategory = errorCode != null && FAILURE_CATEGORIES.contains(errorCode) ? errorCode : null;

        JsonObject tokenUsage = new JsonObject()
                .put("inputTokens", row.getInteger("input_tokens"))
                .put("outputTokens", row.getInteger("output_tokens"))
                .put("cacheReadTokens", row.getInteger("cache_read_tokens"))
                .put("cacheWriteTokens", row.getInteger("cache_write_tokens"))
                .put("reasoningTokens", row.getInteger("reasoning_tokens"));

        JsonObject json = new JsonObject()
                .put("id", Long.toString(row.getLong("id")))
                .put("requestId", row.getString("request_id"))
                .put("traceId", row.getString("trace_id"))
                .put("occurredAt", timestamp(row, "created_at"))
                .put("routeType", row.getString("route_type"))
                .put("inboundProtocol", row.getString("inbound_protocol"))
                .put("upstreamProtocol", upstreamProto == null || upstreamProto.isEmpty() ? null : upstreamProto)
                .put("transcoded", row.getBoolean("transcoded"))
                .put("modelCode", row.getString("model_code"))
                .put("providerId", providerId == null ? null : Long.toString(providerId))
                .put("providerKeyId", providerKeyId == null ? null : providerKeyId.toString())
                .put("apiSurface", row.getString("api_surface"))
                .put("audioDurationMs", row.getInteger("audio_duration_ms"))
                .put("inputCharCount", row.getInteger("input_char_count"))
                .put("statusCode", row.getInteger("status_code"))
                .put("virtualKeyId", Long.toString(row.getLong("virtual_key_id")))
                .put("deptId", Long.toString(row.getLong("dept_id")))
                .put("projectCode", row.getString("project_code") == null ? "" : row.getString("project_code"))
                .put("tokenUsage", tokenUsage)
                .put("ttftMs", ttft)
                .put("durationMs", row.getInteger("latency_ms"))
                .put("failureCategory", failureCategory)
                .put("errorCode", errorCode)
                .put("failureStage", row.getColumnIndex("failure_stage") < 0 ? null : row.getString("failure_stage"))
                .put("upstreamStatus", row.getColumnIndex("upstream_status") < 0 ? null : row.getInteger("upstream_status"))
                .put("billedNanoUsd", Long.toString(row.getLong("billed_nano_usd")));
        if (includeCost) {
            if (row.getColumnIndex("diagnostics_json") >= 0 && row.getValue("diagnostics_json") != null) {
                var details = row.getJsonObject("diagnostics_json");
                details.remove("serverSpan");
                json.put("diagnostics", details);
            }
            json.put("upstreamCostNanoUsd", Long.toString(row.getLong("upstream_cost_nano_usd")));
        }
        return json;
    }

    private record TimeRange(Instant from, Instant to) {
        static TimeRange from(Map<String, Object> params) {
            Instant to = params.get("to") instanceof String s ? Instant.parse(s) : Instant.now();
            Instant from = params.get("from") instanceof String s ? Instant.parse(s) : to.minus(24, ChronoUnit.HOURS);
            if (!from.isBefore(to)) throw ApiException.invalid("from", "'from' must be strictly before 'to'");
            return new TimeRange(from, to);
        }
    }

    private record DimensionSpec(String valueExpr, String labelExpr, String joinClause, String distinctExpr) {
        static DimensionSpec of(String groupBy) {
            if (groupBy == null) throw ApiException.invalid("groupBy", "groupBy is required");
            return switch (groupBy) {
                case "model" -> new DimensionSpec("NULLIF(u.model_code, '')", "COALESCE(NULLIF(u.model_code, ''), '未指定模型')", "", "COALESCE(NULLIF(u.model_code, ''), '__NULL__')");
                case "provider" -> new DimensionSpec("CAST(u.provider_id AS CHAR)", "COALESCE(p.name, IF(u.provider_id IS NULL, '未选定上游', CONCAT('Provider #', u.provider_id)))",
                        "LEFT JOIN gw_provider p ON p.id = u.provider_id ", "COALESCE(CAST(u.provider_id AS CHAR), '__NULL__')");
                case "routeType" -> new DimensionSpec("u.route_type", "u.route_type", "", "u.route_type");
                case "inboundProtocol" -> new DimensionSpec("u.inbound_protocol", "u.inbound_protocol", "", "u.inbound_protocol");
                case "upstreamProtocol" -> new DimensionSpec("NULLIF(u.upstream_protocol, '')", "COALESCE(NULLIF(u.upstream_protocol, ''), '未选定上游')", "", "COALESCE(NULLIF(u.upstream_protocol, ''), '__NULL__')");
                case "dept" -> new DimensionSpec("CAST(u.dept_id AS CHAR)", "COALESCE(d.name, CONCAT('Dept #', u.dept_id))",
                        "LEFT JOIN sys_dept d ON d.id = u.dept_id ", "u.dept_id");
                case "key" -> new DimensionSpec("CAST(u.virtual_key_id AS CHAR)", "COALESCE(k.name, CONCAT('Key #', u.virtual_key_id))",
                        "LEFT JOIN gw_virtual_key k ON k.id = u.virtual_key_id ", "u.virtual_key_id");
                default -> throw ApiException.invalid("groupBy", "Unsupported groupBy dimension");
            };
        }
    }
}
