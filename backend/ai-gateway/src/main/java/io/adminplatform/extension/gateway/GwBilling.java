package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwBilling {
    static final long DEFAULT_MAX_DETAILS_ROWS = 50_000L;
    static final int DETAILS_BATCH_SIZE = 500;
    private static final Duration MAX_DETAILS_SPAN = Duration.ofDays(31);
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private static final String SUMMARY_HEADER = GwCsv.row(
            "month", "group_by", "group_key", "group_label", "dept_id", "dept_name",
            "project_code", "project_name", "budget_nano_usd", "budget_usd",
            "request_count", "media_job_count", "input_tokens", "output_tokens",
            "cache_read_tokens", "cache_write_tokens", "reasoning_tokens",
            "audio_duration_ms", "input_char_count", "cost_nano_usd", "cost_usd",
            "upstream_cost_nano_usd", "upstream_cost_usd", "margin_nano_usd", "margin_usd");

    private static final String DETAILS_HEADER = GwCsv.row(
            "record_type", "record_id", "occurred_at", "dept_id", "dept_name",
            "project_code", "project_name", "virtual_key_id", "virtual_key_name",
            "owner_user_id", "route_type", "api_surface", "model_code",
            "status", "http_status", "input_tokens", "output_tokens",
            "cache_read_tokens", "cache_write_tokens", "reasoning_tokens",
            "audio_duration_ms", "input_char_count", "cost_nano_usd", "cost_usd",
            "upstream_cost_nano_usd", "upstream_cost_usd", "margin_nano_usd", "margin_usd");

    private final Pool pool;
    private final GwLedgerBridge bridge;
    private final long maxDetailsRows;

    GwBilling(Pool pool, GwLedgerBridge bridge) {
        this(pool, bridge, DEFAULT_MAX_DETAILS_ROWS);
    }

    GwBilling(Pool pool, GwLedgerBridge bridge, long maxDetailsRows) {
        this.pool = pool;
        this.bridge = bridge;
        this.maxDetailsRows = maxDetailsRows;
    }

    Future<JsonObject> allocation(RoutingContext ctx) {
        AllocationRequest req = parseAllocationRequest(ctx.get("parameters"));
        return GwScope.keys(pool, actor(ctx))
                .compose(scope -> computeAllocation(scope, req))
                .map(GwBilling::toAllocationJson);
    }

    Future<Void> summaryCsv(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        AllocationRequest req = parseAllocationRequest(params);
        boolean bom = !Boolean.FALSE.equals(params.get("bom"));

        return GwScope.keys(pool, actor(ctx))
                .compose(scope -> computeAllocation(scope, req))
                .map(result -> {
                    HttpServerResponse response = ctx.response();
                    if (response.closed() || response.ended()) {
                        return (Void) null;
                    }
                    String filename = "gw-billing-summary-" + result.month() + "-"
                            + result.groupBy().toLowerCase(Locale.ROOT) + ".csv";
                    response.setStatusCode(200)
                            .putHeader("Content-Type", "text/csv; charset=utf-8")
                            .putHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"")
                            .putHeader("Cache-Control", "no-store")
                            .putHeader("X-Content-Type-Options", "nosniff");
                    String csv = renderSummaryCsv(result, bom);
                    response.end(Buffer.buffer(csv, "UTF-8"));
                    return (Void) null;
                });
    }

    Future<Void> detailsCsv(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        DetailsWindow window = parseDetailsWindow(params);
        Long deptFilter = params.get("deptId") instanceof String dept ? id(dept, "deptId") : null;
        String projectFilter = (String) params.get("projectCode");
        Long virtualKeyFilter = params.get("virtualKeyId") instanceof String key ? id(key, "virtualKeyId") : null;
        boolean bom = !Boolean.FALSE.equals(params.get("bom"));

        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            boolean includeCost = scope.kind() == DataScope.ALL;
            Filter usageFilter = buildDetailsFilter(scope, window.start(), window.end(),
                    deptFilter, projectFilter, virtualKeyFilter);
            Filter mediaFilter = buildDetailsFilter(scope, window.start(), window.end(),
                    deptFilter, projectFilter, virtualKeyFilter);
            mediaFilter.where("billed_nano_usd > 0");

            String usageCountSql = "SELECT COUNT(*) AS cnt FROM gw_usage_log" + usageFilter.whereClause();
            String mediaCountSql = "SELECT COUNT(*) AS cnt FROM gw_media_job" + mediaFilter.whereClause();

            return first(pool, usageCountSql, usageFilter.params().toArray()).compose(uRow -> {
                long usageCount = uRow == null ? 0L : uRow.getLong("cnt");
                return first(pool, mediaCountSql, mediaFilter.params().toArray()).compose(mRow -> {
                    long mediaCount = mRow == null ? 0L : mRow.getLong("cnt");
                    long totalRows = usageCount + mediaCount;
                    if (totalRows > maxDetailsRows) {
                        return Future.failedFuture(ApiException.invalid("range",
                                "Export row count (" + totalRows + ") exceeds maximum limit of " + maxDetailsRows));
                    }
                    return preloadDetailsMetadata(deptFilter, virtualKeyFilter).compose(meta ->
                            streamDetailsCsv(ctx, window, usageFilter, mediaFilter,
                                    usageCount, mediaCount, meta, includeCost, bom));
                });
            });
        });
    }

    private static AllocationRequest parseAllocationRequest(Map<String, Object> params) {
        String monthRaw = (String) params.get("month");
        YearMonth billingMonth;
        try {
            billingMonth = YearMonth.parse(monthRaw);
        } catch (RuntimeException bad) {
            throw ApiException.invalid("month", "month must be formatted as YYYY-MM");
        }
        String groupBy = (String) params.get("groupBy");
        String groupExpr = switch (groupBy) {
            case "DEPT" -> "CAST(dept_id AS CHAR)";
            case "PROJECT" -> "project_code";
            case "KEY" -> "CAST(virtual_key_id AS CHAR)";
            case "MODEL" -> "model_code";
            default -> throw ApiException.invalid("groupBy", "Unsupported groupBy dimension");
        };
        Long deptFilter = params.get("deptId") instanceof String dept ? id(dept, "deptId") : null;
        String projectFilter = (String) params.get("projectCode");
        return new AllocationRequest(billingMonth, groupBy, groupExpr, deptFilter, projectFilter);
    }

    private static DetailsWindow parseDetailsWindow(Map<String, Object> params) {
        String monthRaw = (String) params.get("month");
        String fromRaw = (String) params.get("from");
        String toRaw = (String) params.get("to");

        boolean hasMonth = monthRaw != null && !monthRaw.isBlank();
        boolean hasFrom = fromRaw != null && !fromRaw.isBlank();
        boolean hasTo = toRaw != null && !toRaw.isBlank();

        if (hasMonth && (hasFrom || hasTo)) {
            throw ApiException.invalid("month", "month cannot be combined with from/to");
        }
        if (!hasMonth && !hasFrom && !hasTo) {
            throw ApiException.invalid("month", "Either month or from/to must be provided");
        }
        if (!hasMonth && (!hasFrom || !hasTo)) {
            String missingField = !hasFrom ? "from" : "to";
            throw ApiException.invalid(missingField, "Both from and to must be provided together");
        }

        if (hasMonth) {
            YearMonth ym;
            try {
                ym = YearMonth.parse(monthRaw);
            } catch (RuntimeException bad) {
                throw ApiException.invalid("month", "month must be formatted as YYYY-MM");
            }
            LocalDateTime start = ym.atDay(1).atStartOfDay();
            LocalDateTime end = ym.plusMonths(1).atDay(1).atStartOfDay();
            return new DetailsWindow(start, end, ym.toString());
        }

        Instant from;
        Instant to;
        try {
            from = Instant.parse(fromRaw);
        } catch (DateTimeParseException bad) {
            throw ApiException.invalid("from", "from must be a valid ISO-8601 UTC timestamp");
        }
        try {
            to = Instant.parse(toRaw);
        } catch (DateTimeParseException bad) {
            throw ApiException.invalid("to", "to must be a valid ISO-8601 UTC timestamp");
        }
        if (!from.isBefore(to)) {
            throw ApiException.invalid("from", "'from' must be strictly before 'to'");
        }
        if (Duration.between(from, to).compareTo(MAX_DETAILS_SPAN) > 0) {
            throw ApiException.invalid("to", "Time range must not exceed 31 days");
        }
        String rangeLabel = FILE_TS.format(from) + "-" + FILE_TS.format(to);
        return new DetailsWindow(LocalDateTime.ofInstant(from, ZoneOffset.UTC),
                LocalDateTime.ofInstant(to, ZoneOffset.UTC), rangeLabel);
    }

    private Future<AllocationResult> computeAllocation(GwScope scope, AllocationRequest req) {
        LocalDateTime start = req.billingMonth().atDay(1).atStartOfDay();
        LocalDateTime end = req.billingMonth().plusMonths(1).atDay(1).atStartOfDay();
        boolean includeCost = scope.kind() == DataScope.ALL;

        Filter usageFilter = buildBranchFilter(scope, start, end, req.deptFilter(), req.projectFilter());
        Filter mediaFilter = buildBranchFilter(scope, start, end, req.deptFilter(), req.projectFilter());
        mediaFilter.where("billed_nano_usd > 0");

        String query = """
                SELECT
                  group_key,
                  SUM(req_cnt) AS request_count,
                  SUM(job_cnt) AS media_job_count,
                  COALESCE(SUM(input_tokens), 0) AS input_tokens,
                  COALESCE(SUM(output_tokens), 0) AS output_tokens,
                  COALESCE(SUM(cache_read_tokens), 0) AS cache_read_tokens,
                  COALESCE(SUM(cache_write_tokens), 0) AS cache_write_tokens,
                  COALESCE(SUM(reasoning_tokens), 0) AS reasoning_tokens,
                  COALESCE(SUM(audio_duration_ms), 0) AS audio_duration_ms,
                  COALESCE(SUM(input_char_count), 0) AS input_char_count,
                  CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS cost_nano_usd,
                  CAST(COALESCE(SUM(upstream_cost_nano_usd), 0) AS CHAR) AS upstream_cost_nano_usd
                FROM (
                  SELECT
                    """ + req.groupExpr() + """
                     AS group_key,
                    1 AS req_cnt,
                    0 AS job_cnt,
                    input_tokens,
                    output_tokens,
                    cache_read_tokens,
                    cache_write_tokens,
                    reasoning_tokens,
                    COALESCE(audio_duration_ms, 0) AS audio_duration_ms,
                    COALESCE(input_char_count, 0) AS input_char_count,
                    billed_nano_usd,
                    upstream_cost_nano_usd
                  FROM gw_usage_log
                """ + usageFilter.whereClause() + """

                  UNION ALL
                  SELECT
                    """ + req.groupExpr() + """
                     AS group_key,
                    0 AS req_cnt,
                    1 AS job_cnt,
                    0 AS input_tokens,
                    0 AS output_tokens,
                    0 AS cache_read_tokens,
                    0 AS cache_write_tokens,
                    0 AS reasoning_tokens,
                    0 AS audio_duration_ms,
                    0 AS input_char_count,
                    billed_nano_usd,
                    upstream_cost_nano_usd
                  FROM gw_media_job
                """ + mediaFilter.whereClause() + """

                ) t
                GROUP BY group_key
                """;

        List<Object> combinedArgs = new ArrayList<>(usageFilter.params().size() + mediaFilter.params().size());
        combinedArgs.addAll(usageFilter.params());
        combinedArgs.addAll(mediaFilter.params());

        return sql(pool, query, combinedArgs.toArray()).compose(rows -> {
            List<AggRow> aggRows = new ArrayList<>();
            for (Row row : rows) {
                aggRows.add(new AggRow(
                        row.getString("group_key") == null ? "" : row.getString("group_key"),
                        num(row, "request_count"),
                        num(row, "media_job_count"),
                        num(row, "input_tokens"),
                        num(row, "output_tokens"),
                        num(row, "cache_read_tokens"),
                        num(row, "cache_write_tokens"),
                        num(row, "reasoning_tokens"),
                        num(row, "audio_duration_ms"),
                        num(row, "input_char_count"),
                        new BigInteger(row.getString("cost_nano_usd")),
                        new BigInteger(row.getString("upstream_cost_nano_usd"))));
            }
            aggRows.sort(Comparator.comparing(AggRow::costNanoUsd, Comparator.reverseOrder())
                    .thenComparing(AggRow::groupKey));
            return enrich(req.groupBy(), req.billingMonth(), aggRows).map(items ->
                    new AllocationResult(req.billingMonth(), req.groupBy(), includeCost, aggRows, items,
                            computeTotals(aggRows)));
        });
    }

    private static Filter buildBranchFilter(GwScope scope, LocalDateTime start, LocalDateTime end,
                                            Long deptFilter, String projectFilter) {
        Filter filter = new Filter();
        scope.filterUsage(filter);
        filter.where("created_at >= ?", start);
        filter.where("created_at < ?", end);
        if (deptFilter != null) filter.where("dept_id = ?", deptFilter);
        if (projectFilter != null) filter.where("project_code = ?", projectFilter);
        return filter;
    }

    private static Filter buildDetailsFilter(GwScope scope, LocalDateTime start, LocalDateTime end,
                                             Long deptFilter, String projectFilter, Long virtualKeyFilter) {
        Filter filter = buildBranchFilter(scope, start, end, deptFilter, projectFilter);
        if (virtualKeyFilter != null) filter.where("virtual_key_id = ?", virtualKeyFilter);
        return filter;
    }

    private Future<DetailsMetadata> preloadDetailsMetadata(Long deptFilter, Long virtualKeyFilter) {
        String deptSql = deptFilter != null
                ? "SELECT id, name FROM sys_dept WHERE id = ?"
                : "SELECT id, name FROM sys_dept";
        Object[] deptArgs = deptFilter != null ? new Object[]{deptFilter} : new Object[]{};

        String projectSql = deptFilter != null
                ? "SELECT project_code, name FROM gw_project WHERE dept_id = ?"
                : "SELECT project_code, name FROM gw_project";
        Object[] projectArgs = deptFilter != null ? new Object[]{deptFilter} : new Object[]{};

        String keySql;
        Object[] keyArgs;
        if (virtualKeyFilter != null) {
            keySql = "SELECT id, name FROM gw_virtual_key WHERE id = ?";
            keyArgs = new Object[]{virtualKeyFilter};
        } else if (deptFilter != null) {
            keySql = "SELECT id, name FROM gw_virtual_key WHERE dept_id = ?";
            keyArgs = new Object[]{deptFilter};
        } else {
            keySql = "SELECT id, name FROM gw_virtual_key";
            keyArgs = new Object[]{};
        }

        // Sequential queries to keep MYSQL_POOL_SIZE=1 safe and release connections before streaming.
        return sql(pool, deptSql, deptArgs).compose(deptRows -> {
            Map<Long, String> deptNames = new HashMap<>();
            for (Row row : deptRows) deptNames.put(row.getLong("id"), row.getString("name"));
            return sql(pool, projectSql, projectArgs).compose(projectRows -> {
                Map<String, String> projectNames = new HashMap<>();
                for (Row row : projectRows) projectNames.put(row.getString("project_code"), row.getString("name"));
                return sql(pool, keySql, keyArgs).map(keyRows -> {
                    Map<Long, String> keyNames = new HashMap<>();
                    for (Row row : keyRows) keyNames.put(row.getLong("id"), row.getString("name"));
                    return new DetailsMetadata(deptNames, projectNames, keyNames);
                });
            });
        });
    }

    private Future<Void> streamDetailsCsv(RoutingContext ctx, DetailsWindow window,
                                        Filter usageFilter, Filter mediaFilter,
                                        long usageCount, long mediaCount,
                                        DetailsMetadata meta, boolean includeCost, boolean bom) {
        HttpServerResponse response = ctx.response();
        if (response.closed() || response.ended()) {
            return Future.succeededFuture();
        }
        String filename = "gw-billing-details-" + window.rangeLabel() + ".csv";
        response.setStatusCode(200)
                .setChunked(true)
                .putHeader("Content-Type", "text/csv; charset=utf-8")
                .putHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"")
                .putHeader("Cache-Control", "no-store")
                .putHeader("X-Content-Type-Options", "nosniff");

        AtomicBoolean aborted = new AtomicBoolean(false);
        AtomicReference<Runnable> onAbort = new AtomicReference<>();
        response.closeHandler(ignored -> {
            aborted.set(true);
            Runnable cb = onAbort.getAndSet(null);
            if (cb != null) cb.run();
        });
        response.exceptionHandler(ignored -> {
            aborted.set(true);
            Runnable cb = onAbort.getAndSet(null);
            if (cb != null) cb.run();
        });

        String headerChunk = bom ? GwCsv.UTF8_BOM + DETAILS_HEADER : DETAILS_HEADER;
        return writeChunk(response, aborted, onAbort, Buffer.buffer(headerChunk, "UTF-8"))
                .compose(ignored -> usageCount == 0
                        ? Future.succeededFuture()
                        : streamUsageBatch(response, aborted, onAbort, usageFilter, meta, includeCost, 0L))
                .compose(ignored -> mediaCount == 0
                        ? Future.succeededFuture()
                        : streamMediaBatch(response, aborted, onAbort, mediaFilter, meta, includeCost, 0L))
                .compose(ignored -> {
                    if (!aborted.get() && !response.closed() && !response.ended()) {
                        return response.end();
                    }
                    return Future.succeededFuture();
                })
                .recover(failure -> {
                    if (!response.closed() && !response.ended()) {
                        try {
                            response.end();
                        } catch (RuntimeException ignored) {
                            // Best-effort close on mid-stream error.
                        }
                    }
                    return Future.succeededFuture();
                });
    }

    private Future<Void> streamUsageBatch(HttpServerResponse response, AtomicBoolean aborted,
                                          AtomicReference<Runnable> onAbort, Filter baseFilter,
                                          DetailsMetadata meta, boolean includeCost, long lastId) {
        if (aborted.get() || response.closed() || response.ended()) {
            return Future.succeededFuture();
        }
        String baseWhere = baseFilter.whereClause();
        String where = baseWhere.isEmpty() ? " WHERE id > ?" : baseWhere + " AND id > ?";
        String query = """
                SELECT id, request_id, created_at, dept_id, project_code, virtual_key_id, owner_user_id,
                       route_type, api_surface, model_code, status_code, error_code,
                       input_tokens, output_tokens, cache_read_tokens, cache_write_tokens, reasoning_tokens,
                       audio_duration_ms, input_char_count, billed_nano_usd, upstream_cost_nano_usd
                FROM gw_usage_log
                """ + where + " ORDER BY id ASC LIMIT ?";
        List<Object> args = new ArrayList<>(baseFilter.params().size() + 2);
        args.addAll(baseFilter.params());
        args.add(lastId);
        args.add(DETAILS_BATCH_SIZE);

        return sql(pool, query, args.toArray()).compose(rows -> {
            if (rows.size() == 0 || aborted.get() || response.closed() || response.ended()) {
                return Future.succeededFuture();
            }
            StringBuilder sb = new StringBuilder(rows.size() * 256);
            long nextId = lastId;
            for (Row row : rows) {
                nextId = row.getLong("id");
                sb.append(renderUsageLogRow(row, meta, includeCost));
            }
            final long cursor = nextId;
            final boolean hasMore = rows.size() == DETAILS_BATCH_SIZE;
            return writeChunk(response, aborted, onAbort, Buffer.buffer(sb.toString(), "UTF-8"))
                    .compose(ignored -> hasMore
                            ? streamUsageBatch(response, aborted, onAbort, baseFilter, meta, includeCost, cursor)
                            : Future.succeededFuture());
        });
    }

    private Future<Void> streamMediaBatch(HttpServerResponse response, AtomicBoolean aborted,
                                          AtomicReference<Runnable> onAbort, Filter baseFilter,
                                          DetailsMetadata meta, boolean includeCost, long lastId) {
        if (aborted.get() || response.closed() || response.ended()) {
            return Future.succeededFuture();
        }
        String baseWhere = baseFilter.whereClause();
        String where = baseWhere.isEmpty() ? " WHERE id > ?" : baseWhere + " AND id > ?";
        String query = """
                SELECT id, job_id, created_at, dept_id, project_code, virtual_key_id, owner_user_id,
                       route_type, model_code, status, billed_nano_usd, upstream_cost_nano_usd
                FROM gw_media_job
                """ + where + " ORDER BY id ASC LIMIT ?";
        List<Object> args = new ArrayList<>(baseFilter.params().size() + 2);
        args.addAll(baseFilter.params());
        args.add(lastId);
        args.add(DETAILS_BATCH_SIZE);

        return sql(pool, query, args.toArray()).compose(rows -> {
            if (rows.size() == 0 || aborted.get() || response.closed() || response.ended()) {
                return Future.succeededFuture();
            }
            StringBuilder sb = new StringBuilder(rows.size() * 256);
            long nextId = lastId;
            for (Row row : rows) {
                nextId = row.getLong("id");
                sb.append(renderMediaJobRow(row, meta, includeCost));
            }
            final long cursor = nextId;
            final boolean hasMore = rows.size() == DETAILS_BATCH_SIZE;
            return writeChunk(response, aborted, onAbort, Buffer.buffer(sb.toString(), "UTF-8"))
                    .compose(ignored -> hasMore
                            ? streamMediaBatch(response, aborted, onAbort, baseFilter, meta, includeCost, cursor)
                            : Future.succeededFuture());
        });
    }

    private static Future<Void> writeChunk(HttpServerResponse response, AtomicBoolean aborted,
                                           AtomicReference<Runnable> onAbort, Buffer chunk) {
        if (aborted.get() || response.closed() || response.ended()) {
            return Future.succeededFuture();
        }
        Future<Void> writeFuture = response.write(chunk);
        if (!response.writeQueueFull()) {
            return writeFuture;
        }
        Promise<Void> drained = Promise.promise();
        onAbort.set(drained::tryComplete);
        response.drainHandler(ignored -> {
            response.drainHandler(null);
            onAbort.set(null);
            drained.tryComplete();
        });
        writeFuture.onFailure(failure -> {
            response.drainHandler(null);
            onAbort.set(null);
            drained.tryFail(failure);
        });
        return drained.future();
    }

    private static String renderUsageLogRow(Row row, DetailsMetadata meta, boolean includeCost) {
        long deptId = row.getLong("dept_id");
        String projectCode = row.getString("project_code");
        String normalizedProject = projectCode == null ? "" : projectCode;
        long keyId = row.getLong("virtual_key_id");
        Integer httpStatus = row.getInteger("status_code");
        String errorCode = row.getString("error_code");
        String status = (httpStatus != null && httpStatus >= 200 && httpStatus < 300 && (errorCode == null || errorCode.isBlank()))
                ? "SUCCEEDED"
                : (errorCode != null && !errorCode.isBlank() ? errorCode : "FAILED");

        BigInteger cost = BigInteger.valueOf(row.getLong("billed_nano_usd"));
        BigInteger upstream = BigInteger.valueOf(row.getLong("upstream_cost_nano_usd"));
        BigInteger margin = cost.subtract(upstream);

        return GwCsv.row(
                "USAGE_LOG",
                GwCsv.sanitizeTextCell(row.getString("request_id")),
                GwCsv.sanitizeTextCell(timestamp(row, "created_at")),
                GwCsv.numericCell(deptId),
                GwCsv.sanitizeTextCell(meta.deptNames().get(deptId)),
                GwCsv.sanitizeTextCell(normalizedProject),
                GwCsv.sanitizeTextCell(normalizedProject.isEmpty() ? "" : meta.projectNames().get(normalizedProject)),
                GwCsv.numericCell(keyId),
                GwCsv.sanitizeTextCell(meta.keyNames().get(keyId)),
                GwCsv.numericCell(row.getLong("owner_user_id")),
                GwCsv.sanitizeTextCell(row.getString("route_type")),
                GwCsv.sanitizeTextCell(row.getString("api_surface")),
                GwCsv.sanitizeTextCell(row.getString("model_code")),
                GwCsv.sanitizeTextCell(status),
                GwCsv.numericCell(httpStatus),
                GwCsv.numericCell(row.getInteger("input_tokens")),
                GwCsv.numericCell(row.getInteger("output_tokens")),
                GwCsv.numericCell(row.getInteger("cache_read_tokens")),
                GwCsv.numericCell(row.getInteger("cache_write_tokens")),
                GwCsv.numericCell(row.getInteger("reasoning_tokens")),
                GwCsv.numericCell(row.getInteger("audio_duration_ms")),
                GwCsv.numericCell(row.getInteger("input_char_count")),
                GwCsv.numericCell(cost),
                GwCsv.numericCell(GwCsv.formatNanoUsd(cost)),
                includeCost ? GwCsv.numericCell(upstream) : "",
                includeCost ? GwCsv.numericCell(GwCsv.formatNanoUsd(upstream)) : "",
                includeCost ? GwCsv.numericCell(margin) : "",
                includeCost ? GwCsv.numericCell(GwCsv.formatNanoUsd(margin)) : "");
    }

    private static String renderMediaJobRow(Row row, DetailsMetadata meta, boolean includeCost) {
        long deptId = row.getLong("dept_id");
        String projectCode = row.getString("project_code");
        String normalizedProject = projectCode == null ? "" : projectCode;
        long keyId = row.getLong("virtual_key_id");

        BigInteger cost = BigInteger.valueOf(row.getLong("billed_nano_usd"));
        BigInteger upstream = BigInteger.valueOf(row.getLong("upstream_cost_nano_usd"));
        BigInteger margin = cost.subtract(upstream);

        return GwCsv.row(
                "MEDIA_JOB",
                GwCsv.sanitizeTextCell(row.getString("job_id")),
                GwCsv.sanitizeTextCell(timestamp(row, "created_at")),
                GwCsv.numericCell(deptId),
                GwCsv.sanitizeTextCell(meta.deptNames().get(deptId)),
                GwCsv.sanitizeTextCell(normalizedProject),
                GwCsv.sanitizeTextCell(normalizedProject.isEmpty() ? "" : meta.projectNames().get(normalizedProject)),
                GwCsv.numericCell(keyId),
                GwCsv.sanitizeTextCell(meta.keyNames().get(keyId)),
                GwCsv.numericCell(row.getLong("owner_user_id")),
                GwCsv.sanitizeTextCell(row.getString("route_type")),
                "media_async",
                GwCsv.sanitizeTextCell(row.getString("model_code")),
                GwCsv.sanitizeTextCell(row.getString("status")),
                "",
                "0",
                "0",
                "0",
                "0",
                "0",
                "0",
                "0",
                GwCsv.numericCell(cost),
                GwCsv.numericCell(GwCsv.formatNanoUsd(cost)),
                includeCost ? GwCsv.numericCell(upstream) : "",
                includeCost ? GwCsv.numericCell(GwCsv.formatNanoUsd(upstream)) : "",
                includeCost ? GwCsv.numericCell(margin) : "",
                includeCost ? GwCsv.numericCell(GwCsv.formatNanoUsd(margin)) : "");
    }

    private static String renderSummaryCsv(AllocationResult result, boolean bom) {
        StringBuilder sb = new StringBuilder();
        if (bom) sb.append(GwCsv.UTF8_BOM);
        sb.append(SUMMARY_HEADER);

        String monthStr = GwCsv.sanitizeTextCell(result.month().toString());
        String groupByStr = GwCsv.sanitizeTextCell(result.groupBy());
        boolean includeCost = result.includeCost();

        for (int i = 0; i < result.rows().size(); i++) {
            AggRow r = result.rows().get(i);
            ItemMeta m = result.metas().get(i);
            String budgetUsd = m.budgetNanoUsd() == null
                    ? ""
                    : GwCsv.numericCell(GwCsv.formatNanoUsd(new BigInteger(m.budgetNanoUsd())));
            BigInteger margin = r.costNanoUsd().subtract(r.upstreamCostNanoUsd());

            sb.append(GwCsv.row(
                    monthStr,
                    groupByStr,
                    GwCsv.sanitizeTextCell(r.groupKey()),
                    GwCsv.sanitizeTextCell(m.groupLabel()),
                    GwCsv.numericCell(m.deptId()),
                    GwCsv.sanitizeTextCell(m.deptName()),
                    GwCsv.sanitizeTextCell(m.projectCode()),
                    GwCsv.sanitizeTextCell(m.projectName()),
                    GwCsv.numericCell(m.budgetNanoUsd()),
                    budgetUsd,
                    GwCsv.numericCell(r.requestCount()),
                    GwCsv.numericCell(r.mediaJobCount()),
                    GwCsv.numericCell(r.inputTokens()),
                    GwCsv.numericCell(r.outputTokens()),
                    GwCsv.numericCell(r.cacheReadTokens()),
                    GwCsv.numericCell(r.cacheWriteTokens()),
                    GwCsv.numericCell(r.reasoningTokens()),
                    GwCsv.numericCell(r.audioDurationMs()),
                    GwCsv.numericCell(r.inputCharCount()),
                    GwCsv.numericCell(r.costNanoUsd()),
                    GwCsv.numericCell(GwCsv.formatNanoUsd(r.costNanoUsd())),
                    includeCost ? GwCsv.numericCell(r.upstreamCostNanoUsd()) : "",
                    includeCost ? GwCsv.numericCell(GwCsv.formatNanoUsd(r.upstreamCostNanoUsd())) : "",
                    includeCost ? GwCsv.numericCell(margin) : "",
                    includeCost ? GwCsv.numericCell(GwCsv.formatNanoUsd(margin)) : ""));
        }

        Totals t = result.totals();
        BigInteger totalMargin = t.costNanoUsd().subtract(t.upstreamCostNanoUsd());
        sb.append(GwCsv.row(
                monthStr,
                groupByStr,
                "TOTAL",
                "TOTAL",
                "",
                "",
                "",
                "",
                "",
                "",
                GwCsv.numericCell(t.requestCount()),
                GwCsv.numericCell(t.mediaJobCount()),
                GwCsv.numericCell(t.inputTokens()),
                GwCsv.numericCell(t.outputTokens()),
                GwCsv.numericCell(t.cacheReadTokens()),
                GwCsv.numericCell(t.cacheWriteTokens()),
                GwCsv.numericCell(t.reasoningTokens()),
                GwCsv.numericCell(t.audioDurationMs()),
                GwCsv.numericCell(t.inputCharCount()),
                GwCsv.numericCell(t.costNanoUsd()),
                GwCsv.numericCell(GwCsv.formatNanoUsd(t.costNanoUsd())),
                includeCost ? GwCsv.numericCell(t.upstreamCostNanoUsd()) : "",
                includeCost ? GwCsv.numericCell(GwCsv.formatNanoUsd(t.upstreamCostNanoUsd())) : "",
                includeCost ? GwCsv.numericCell(totalMargin) : "",
                includeCost ? GwCsv.numericCell(GwCsv.formatNanoUsd(totalMargin)) : ""));

        return sb.toString();
    }

    private Future<List<ItemMeta>> enrich(String groupBy, YearMonth billingMonth, List<AggRow> rows) {
        if (rows.isEmpty()) return Future.succeededFuture(List.of());
        return switch (groupBy) {
            case "DEPT" -> enrichDept(billingMonth, rows);
            case "PROJECT" -> enrichProject(rows);
            case "KEY" -> enrichKey(rows);
            case "MODEL" -> Future.succeededFuture(rows.stream()
                    .map(r -> new ItemMeta(
                            r.groupKey().isEmpty() ? "未指定模型" : r.groupKey(),
                            null, null, null, null, null))
                    .toList());
            default -> Future.failedFuture(ApiException.invalid("groupBy", "Unsupported groupBy dimension"));
        };
    }

    private Future<List<ItemMeta>> enrichDept(YearMonth month, List<AggRow> rows) {
        List<Long> deptIds = rows.stream().map(r -> Long.parseLong(r.groupKey())).distinct().toList();
        return loadDeptNames(deptIds).compose(deptNames -> {
            Map<Long, String> budgets = new HashMap<>();
            Future<Void> chain = Future.succeededFuture();
            for (Long deptId : deptIds) {
                chain = chain.compose(ignored -> bridge == null
                        ? Future.succeededFuture()
                        : bridge.getDeptMonthlySnapshot(deptId, month).map(snapshot -> {
                            budgets.put(deptId, snapshot.budgetLimitNanoUsd());
                            return (Void) null;
                        }));
            }
            return chain.map(ignored -> rows.stream().map(r -> {
                long deptId = Long.parseLong(r.groupKey());
                String deptName = deptNames.get(deptId);
                String label = deptName != null && !deptName.isBlank() ? deptName : "Dept #" + deptId;
                return new ItemMeta(label, Long.toString(deptId), deptName, null, null,
                        budgets.getOrDefault(deptId, "0"));
            }).toList());
        });
    }

    private Future<List<ItemMeta>> enrichProject(List<AggRow> rows) {
        Set<String> codes = new LinkedHashSet<>();
        for (AggRow r : rows) {
            if (!r.groupKey().isEmpty()) codes.add(r.groupKey());
        }
        return loadProjects(codes).compose(projects -> {
            Set<Long> deptIds = new LinkedHashSet<>();
            projects.values().forEach(p -> deptIds.add(p.deptId()));
            return loadDeptNames(deptIds).map(deptNames -> rows.stream().map(r -> {
                String code = r.groupKey();
                if (code.isEmpty()) {
                    return new ItemMeta("未归属项目", null, null, "", null, null);
                }
                ProjectMeta p = projects.get(code);
                if (p == null) {
                    return new ItemMeta(code, null, null, code, null, null);
                }
                String budget = p.monthlyBudgetNanoUsd() > 0 ? Long.toString(p.monthlyBudgetNanoUsd()) : null;
                return new ItemMeta(p.name(), Long.toString(p.deptId()), deptNames.get(p.deptId()),
                        code, p.name(), budget);
            }).toList());
        });
    }

    private Future<List<ItemMeta>> enrichKey(List<AggRow> rows) {
        Set<Long> keyIds = new LinkedHashSet<>();
        for (AggRow r : rows) keyIds.add(Long.parseLong(r.groupKey()));
        return loadKeys(keyIds).compose(keys -> {
            Set<Long> deptIds = new LinkedHashSet<>();
            Set<String> projectCodes = new LinkedHashSet<>();
            for (KeyMeta k : keys.values()) {
                deptIds.add(k.deptId());
                if (!k.projectCode().isEmpty()) projectCodes.add(k.projectCode());
            }
            return loadDeptNames(deptIds).compose(deptNames ->
                    loadProjects(projectCodes).map(projects -> rows.stream().map(r -> {
                        long keyId = Long.parseLong(r.groupKey());
                        KeyMeta k = keys.get(keyId);
                        if (k == null) {
                            return new ItemMeta("Key #" + keyId, null, null, null, null, null);
                        }
                        String code = k.projectCode().isEmpty() ? null : k.projectCode();
                        ProjectMeta p = code == null ? null : projects.get(code);
                        String budget = k.monthlyQuotaNanoUsd() == null ? null : Long.toString(k.monthlyQuotaNanoUsd());
                        return new ItemMeta(k.name(), Long.toString(k.deptId()), deptNames.get(k.deptId()),
                                code, p == null ? null : p.name(), budget);
                    }).toList()));
        });
    }

    private Future<Map<Long, String>> loadDeptNames(Iterable<Long> ids) {
        List<Long> idList = new ArrayList<>();
        ids.forEach(idList::add);
        if (idList.isEmpty()) return Future.succeededFuture(Map.of());
        String marks = String.join(",", Collections.nCopies(idList.size(), "?"));
        return sql(pool, "SELECT id, name FROM sys_dept WHERE id IN (" + marks + ")", idList.toArray()).map(rows -> {
            Map<Long, String> map = new HashMap<>();
            for (Row row : rows) map.put(row.getLong("id"), row.getString("name"));
            return map;
        });
    }

    private Future<Map<String, ProjectMeta>> loadProjects(Set<String> codes) {
        if (codes.isEmpty()) return Future.succeededFuture(Map.of());
        String marks = String.join(",", Collections.nCopies(codes.size(), "?"));
        return sql(pool, "SELECT project_code, name, dept_id, monthly_budget_nano_usd FROM gw_project WHERE project_code IN (" + marks + ")",
                codes.toArray()).map(rows -> {
            Map<String, ProjectMeta> map = new HashMap<>();
            for (Row row : rows) {
                map.put(row.getString("project_code"), new ProjectMeta(
                        row.getString("project_code"),
                        row.getString("name"),
                        row.getLong("dept_id"),
                        row.getLong("monthly_budget_nano_usd")));
            }
            return map;
        });
    }

    private Future<Map<Long, KeyMeta>> loadKeys(Set<Long> ids) {
        if (ids.isEmpty()) return Future.succeededFuture(Map.of());
        String marks = String.join(",", Collections.nCopies(ids.size(), "?"));
        return sql(pool, "SELECT id, name, dept_id, project_code, monthly_quota_nano_usd FROM gw_virtual_key WHERE id IN (" + marks + ")",
                ids.toArray()).map(rows -> {
            Map<Long, KeyMeta> map = new HashMap<>();
            for (Row row : rows) {
                String code = row.getString("project_code");
                map.put(row.getLong("id"), new KeyMeta(
                        row.getLong("id"),
                        row.getString("name"),
                        row.getLong("dept_id"),
                        code == null ? "" : code,
                        row.getLong("monthly_quota_nano_usd")));
            }
            return map;
        });
    }

    private static Totals computeTotals(List<AggRow> rows) {
        long totalReq = 0L;
        long totalMedia = 0L;
        long totalIn = 0L;
        long totalOut = 0L;
        long totalCacheRead = 0L;
        long totalCacheWrite = 0L;
        long totalReasoning = 0L;
        long totalAudioMs = 0L;
        long totalChars = 0L;
        BigInteger totalCost = BigInteger.ZERO;
        BigInteger totalUpstream = BigInteger.ZERO;
        for (AggRow r : rows) {
            totalReq += r.requestCount();
            totalMedia += r.mediaJobCount();
            totalIn += r.inputTokens();
            totalOut += r.outputTokens();
            totalCacheRead += r.cacheReadTokens();
            totalCacheWrite += r.cacheWriteTokens();
            totalReasoning += r.reasoningTokens();
            totalAudioMs += r.audioDurationMs();
            totalChars += r.inputCharCount();
            totalCost = totalCost.add(r.costNanoUsd());
            totalUpstream = totalUpstream.add(r.upstreamCostNanoUsd());
        }
        return new Totals(totalReq, totalMedia, totalIn, totalOut, totalCacheRead, totalCacheWrite,
                totalReasoning, totalAudioMs, totalChars, totalCost, totalUpstream);
    }

    private static JsonObject toAllocationJson(AllocationResult result) {
        JsonArray items = new JsonArray();
        for (int i = 0; i < result.rows().size(); i++) {
            AggRow r = result.rows().get(i);
            ItemMeta m = result.metas().get(i);
            JsonObject item = new JsonObject()
                    .put("groupKey", r.groupKey())
                    .put("groupLabel", m.groupLabel())
                    .put("deptId", m.deptId())
                    .put("deptName", m.deptName())
                    .put("projectCode", m.projectCode())
                    .put("projectName", m.projectName())
                    .put("budgetNanoUsd", m.budgetNanoUsd())
                    .put("requestCount", r.requestCount())
                    .put("mediaJobCount", r.mediaJobCount())
                    .put("inputTokens", r.inputTokens())
                    .put("outputTokens", r.outputTokens())
                    .put("cacheReadTokens", r.cacheReadTokens())
                    .put("cacheWriteTokens", r.cacheWriteTokens())
                    .put("reasoningTokens", r.reasoningTokens())
                    .put("audioDurationMs", r.audioDurationMs())
                    .put("inputCharCount", r.inputCharCount())
                    .put("costNanoUsd", r.costNanoUsd().toString());
            if (result.includeCost()) {
                item.put("upstreamCostNanoUsd", r.upstreamCostNanoUsd().toString())
                        .put("marginNanoUsd", r.costNanoUsd().subtract(r.upstreamCostNanoUsd()).toString());
            } else {
                item.putNull("upstreamCostNanoUsd").putNull("marginNanoUsd");
            }
            items.add(item);
        }

        Totals t = result.totals();
        JsonObject totals = new JsonObject()
                .put("requestCount", t.requestCount())
                .put("mediaJobCount", t.mediaJobCount())
                .put("inputTokens", t.inputTokens())
                .put("outputTokens", t.outputTokens())
                .put("cacheReadTokens", t.cacheReadTokens())
                .put("cacheWriteTokens", t.cacheWriteTokens())
                .put("reasoningTokens", t.reasoningTokens())
                .put("audioDurationMs", t.audioDurationMs())
                .put("inputCharCount", t.inputCharCount())
                .put("costNanoUsd", t.costNanoUsd().toString());
        if (result.includeCost()) {
            totals.put("upstreamCostNanoUsd", t.upstreamCostNanoUsd().toString())
                    .put("marginNanoUsd", t.costNanoUsd().subtract(t.upstreamCostNanoUsd()).toString());
        } else {
            totals.putNull("upstreamCostNanoUsd").putNull("marginNanoUsd");
        }

        return new JsonObject()
                .put("month", result.month().toString())
                .put("groupBy", result.groupBy())
                .put("totals", totals)
                .put("items", items);
    }

    private static long num(Row row, String column) {
        Object val = row.getValue(column);
        return val instanceof Number n ? n.longValue() : 0L;
    }

    private record AllocationRequest(YearMonth billingMonth, String groupBy, String groupExpr,
                                     Long deptFilter, String projectFilter) {}

    private record DetailsWindow(LocalDateTime start, LocalDateTime end, String rangeLabel) {}

    private record DetailsMetadata(Map<Long, String> deptNames, Map<String, String> projectNames,
                                   Map<Long, String> keyNames) {}

    private record AllocationResult(YearMonth month, String groupBy, boolean includeCost,
                                    List<AggRow> rows, List<ItemMeta> metas, Totals totals) {}

    private record Totals(long requestCount, long mediaJobCount, long inputTokens, long outputTokens,
                          long cacheReadTokens, long cacheWriteTokens, long reasoningTokens,
                          long audioDurationMs, long inputCharCount,
                          BigInteger costNanoUsd, BigInteger upstreamCostNanoUsd) {}

    private record AggRow(String groupKey, long requestCount, long mediaJobCount, long inputTokens,
                          long outputTokens, long cacheReadTokens, long cacheWriteTokens, long reasoningTokens,
                          long audioDurationMs, long inputCharCount, BigInteger costNanoUsd,
                          BigInteger upstreamCostNanoUsd) {}

    private record ItemMeta(String groupLabel, String deptId, String deptName, String projectCode,
                            String projectName, String budgetNanoUsd) {}

    private record ProjectMeta(String projectCode, String name, long deptId, long monthlyBudgetNanoUsd) {}

    private record KeyMeta(long id, String name, long deptId, String projectCode, Long monthlyQuotaNanoUsd) {}
}
