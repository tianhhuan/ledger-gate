package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.adminplatform.api.PageQuery;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwMediaJobs {
    private final Vertx vertx;
    private final Pool pool;
    private final GwLedgerBridge bridge;
    private final GwRateLimitAndBudgetService limits;
    private final GwMediaService mediaService;

    GwMediaJobs(Vertx vertx, Pool pool, GwLedgerBridge bridge,
                GwRateLimitAndBudgetService limits, GwMediaService mediaService) {
        this.vertx = vertx;
        this.pool = pool;
        this.bridge = bridge;
        this.limits = limits;
        this.mediaService = mediaService;
    }

    Future<JsonObject> list(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        PageQuery page = page(ctx);
        Instant to = parseTimestamp(params.get("to"), Instant.now());
        Instant from = parseTimestamp(params.get("from"), to.minus(24, ChronoUnit.HOURS));
        if (!from.isBefore(to)) {
            throw ApiException.invalid("from", "from must be strictly before to");
        }
        String routeType = (String) params.get("routeType");
        String status = (String) params.get("status");
        String inboundProtocol = (String) params.get("inboundProtocol");
        String upstreamProtocol = (String) params.get("upstreamProtocol");
        String modelCode = (String) params.get("modelCode");
        Long virtualKeyId = optionalId(params.get("virtualKeyId"), "virtualKeyId");
        Long deptId = optionalId(params.get("deptId"), "deptId");

        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            boolean includeCost = scope.kind() == DataScope.ALL;
            List<String> clauses = new ArrayList<>();
            List<Object> args = new ArrayList<>();
            clauses.add("created_at >= ? AND created_at < ?");
            args.add(LocalDateTime.ofInstant(from, ZoneOffset.UTC));
            args.add(LocalDateTime.ofInstant(to, ZoneOffset.UTC));
            switch (scope.kind()) {
                case ALL -> {}
                case DEPT, CUSTOM -> {
                    if (scope.departments().isEmpty()) { clauses.add("1=0"); }
                    else {
                        clauses.add("dept_id IN (" + String.join(",", java.util.Collections.nCopies(scope.departments().size(), "?")) + ")");
                        args.addAll(scope.departments());
                    }
                }
                case SELF -> { clauses.add("owner_user_id = ?"); args.add(scope.userId()); }
            }
            if (routeType != null) { clauses.add("route_type = ?"); args.add(routeType); }
            if (status != null) { clauses.add("status = ?"); args.add(status); }
            if (inboundProtocol != null) { clauses.add("inbound_protocol = ?"); args.add(inboundProtocol); }
            if (upstreamProtocol != null) { clauses.add("upstream_protocol = ?"); args.add(upstreamProtocol); }
            if (modelCode != null) { clauses.add("model_code = ?"); args.add(modelCode); }
            if (virtualKeyId != null) { clauses.add("virtual_key_id = ?"); args.add(virtualKeyId); }
            if (deptId != null) { clauses.add("dept_id = ?"); args.add(deptId); }

            String where = " WHERE " + String.join(" AND ", clauses);
            String countSql = "SELECT COUNT(*) AS total FROM gw_media_job" + where;
            String listSql = "SELECT * FROM gw_media_job" + where + " ORDER BY created_at DESC, job_id DESC LIMIT ? OFFSET ?";
            List<Object> listArgs = new ArrayList<>(args);
            listArgs.add(page.pageSize());
            listArgs.add(page.offset());

            return Future.all(
                    pool.preparedQuery(countSql).execute(Tuple.from(args)),
                    pool.preparedQuery(listSql).execute(Tuple.from(listArgs))
            ).map(all -> {
                io.vertx.sqlclient.RowSet<Row> countRows = all.resultAt(0);
                io.vertx.sqlclient.RowSet<Row> itemRows = all.resultAt(1);
                long total = countRows.iterator().next().getLong("total");
                JsonArray items = new JsonArray();
                for (Row row : itemRows) {
                    items.add(GwMediaJobSupport.toView(row, includeCost));
                }
                return new JsonObject()
                        .put("items", items)
                        .put("total", total)
                        .put("page", page.page())
                        .put("pageSize", page.pageSize());
            });
        });
    }

    Future<JsonObject> get(RoutingContext ctx) {
        String jobId = jobId(ctx);
        return GwScope.keys(pool, actor(ctx)).compose(scope ->
                findJob(jobId).map(row -> {
                    if (!scope.seesUsage(row.getLong("owner_user_id"), row.getLong("dept_id"))) {
                        throw ApiException.forbidden();
                    }
                    return GwMediaJobSupport.toView(row, scope.kind() == DataScope.ALL);
                }));
    }

    Future<JsonObject> cancel(RoutingContext ctx) {
        String jobId = jobId(ctx);
        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            boolean includeCost = scope.kind() == DataScope.ALL;
            return findJob(jobId).compose(row -> {
                if (!scope.seesUsage(row.getLong("owner_user_id"), row.getLong("dept_id"))) {
                    throw ApiException.forbidden();
                }
                String currentStatus = row.getString("status");
                if ("CANCELED".equals(currentStatus)) {
                    return Future.succeededFuture(GwMediaJobSupport.toView(row, includeCost));
                }
                if (!"QUEUED".equals(currentStatus) && !"RUNNING".equals(currentStatus)) {
                    throw ApiException.conflict("Media job is already in terminal state " + currentStatus);
                }
                long keyId = row.getLong("virtual_key_id");
                long deptId = row.getLong("dept_id");
                long estimatedCost = row.getLong("estimated_cost_nano_usd");
                Long holdId = row.getLong("ledger_hold_id");
                long providerId = row.getLong("provider_id");
                String upstreamProtocol = row.getString("upstream_protocol");
                String upstreamTaskId = row.getString("upstream_task_id");
                Instant createdAt = row.getLocalDateTime("created_at").toInstant(ZoneOffset.UTC);
                YearMonth cycle = YearMonth.from(createdAt.atOffset(ZoneOffset.UTC));

                return pool.preparedQuery("""
                        UPDATE gw_media_job SET status='CANCELED', billed_nano_usd=0, upstream_cost_nano_usd=0,
                            updated_at=UTC_TIMESTAMP(3), completed_at=UTC_TIMESTAMP(3)
                        WHERE job_id=? AND status IN ('QUEUED','RUNNING')
                        """).execute(Tuple.of(jobId)).compose(res -> {
                    if (res.rowCount() == 0) {
                        return findJob(jobId).map(latest -> {
                            String latestStatus = latest.getString("status");
                            if ("CANCELED".equals(latestStatus)) {
                                return GwMediaJobSupport.toView(latest, includeCost);
                            }
                            throw ApiException.conflict("Media job is already in terminal state " + latestStatus);
                        });
                    }
                    // Best-effort upstream cancel (do not fail if upstream rejects or times out)
                    mediaService.notifyUpstreamCancel(ctx, providerId, upstreamProtocol, upstreamTaskId);
                    return bridge.voidMediaHold(jobId, holdId, "Canceled by user")
                            .compose(ignored -> limits.settleOrReleaseMedia(keyId, deptId, cycle, estimatedCost, 0L))
                            .compose(ignored -> findJob(jobId))
                            .map(updated -> {
                                GwMediaJobSupport.publishEvent(vertx, updated);
                                return GwMediaJobSupport.toView(updated, includeCost);
                            });
                });
            });
        });
    }

    private Future<Row> findJob(String jobId) {
        return pool.preparedQuery("SELECT * FROM gw_media_job WHERE job_id = ?").execute(Tuple.of(jobId))
                .map(rows -> {
                    if (!rows.iterator().hasNext()) throw ApiException.missing();
                    return rows.iterator().next();
                });
    }

    private static String jobId(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        Object raw = params == null ? ctx.pathParam("jobId") : params.get("jobId");
        if (raw instanceof String s && s.matches("^[A-Za-z0-9_-]{1,128}$")) return s;
        throw ApiException.invalid("jobId", "Invalid media jobId");
    }

    private static Instant parseTimestamp(Object value, Instant fallback) {
        if (value == null) return fallback;
        try {
            return Instant.parse(value.toString());
        } catch (RuntimeException bad) {
            throw ApiException.invalid("timestamp", "Invalid UTC timestamp");
        }
    }

    private static Long optionalId(Object value, String field) {
        if (value == null) return null;
        try {
            long parsed = Long.parseLong(value.toString());
            if (parsed < 1) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException bad) {
            throw ApiException.invalid(field, "A positive integer id is required");
        }
    }
}
