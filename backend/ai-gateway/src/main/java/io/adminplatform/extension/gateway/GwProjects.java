package io.adminplatform.extension.gateway;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.adminplatform.api.PageQuery;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwProjects {
    private static final Pattern PROJECT_CODE_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{1,63}$");
    private final Pool pool;
    private final GwEpochService epochs;

    GwProjects(Pool pool, GwEpochService epochs) {
        this.pool = pool;
        this.epochs = epochs;
    }

    Future<JsonObject> list(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        long pageNum = ((Number) params.getOrDefault("page", 1)).longValue();
        int pageSize = ((Number) params.getOrDefault("size", 20)).intValue();
        PageQuery page = new PageQuery(pageNum, pageSize, (String) params.get("keyword"), null, params);
        Actor actor = actor(ctx);

        return GwScope.keys(pool, actor).compose(scope -> {
            var filter = new Filter();
            filterReadable(actor, scope, filter);
            if (params.get("deptId") instanceof String dept) {
                filter.where("p.dept_id=?", id(dept, "deptId"));
            }
            if (params.get("status") instanceof String status) {
                filter.where("p.status=?", status);
            }
            if (page.keyword() != null && !page.keyword().isBlank()) {
                filter.keyword("(p.project_code LIKE ? ESCAPE '!' OR p.name LIKE ? ESCAPE '!')", page.keyword().trim());
            }
            String from = " FROM gw_project p LEFT JOIN sys_dept d ON d.id = p.dept_id" + filter.whereClause();
            return first(pool, "SELECT COUNT(*) AS total" + from, filter.params().toArray()).compose(count -> {
                long total = count.getLong("total");
                if (page.offset() >= total) {
                    return Future.succeededFuture(page.result(List.of(), total));
                }
                var args = new ArrayList<>(filter.params());
                args.add(page.pageSize());
                args.add(page.offset());
                return sql(pool, "SELECT p.*, d.name AS dept_name" + from + " ORDER BY p.id DESC LIMIT ? OFFSET ?", args.toArray())
                        .map(rows -> {
                            var items = new ArrayList<JsonObject>();
                            for (Row row : rows) items.add(view(row));
                            return page.result(items, total);
                        });
            });
        });
    }

    Future<JsonObject> get(RoutingContext ctx) {
        Actor actor = actor(ctx);
        long projectId = id(ctx.pathParam("projectId"), "projectId");
        return GwScope.keys(pool, actor).compose(scope -> {
            var filter = new Filter().where("p.id=?", projectId);
            filterReadable(actor, scope, filter);
            return requireRow(pool, """
                    SELECT p.*, d.name AS dept_name
                    FROM gw_project p LEFT JOIN sys_dept d ON d.id = p.dept_id
                    """ + filter.whereClause(), filter.params().toArray()).map(GwProjects::view);
        });
    }

    Future<JsonObject> create(RoutingContext ctx) {
        JsonObject body = body(ctx);
        String projectCode = body.getString("projectCode");
        if (projectCode == null || !PROJECT_CODE_PATTERN.matcher(projectCode).matches()) {
            throw ApiException.invalid("projectCode", "Invalid projectCode format");
        }
        String rawName = body.getString("name");
        if (rawName == null || rawName.isBlank()) {
            throw ApiException.invalid("name", "Project name must not be blank");
        }
        String name = rawName.trim();
        long deptId = id(body.getString("deptId"), "deptId");
        String description = body.getString("description");
        Integer maxConcurrentRequests = GwKeyPolicy.concurrentRequests(body, "");
        Long monthlyBudget = amount(body, "monthlyBudgetNanoUsd");
        if (monthlyBudget == null || monthlyBudget < 0) {
            throw ApiException.invalid("monthlyBudgetNanoUsd", "monthlyBudgetNanoUsd must be a non-negative integer string");
        }
        Actor actor = actor(ctx);

        return pool.withTransaction(conn -> GwScope.keys(conn, actor).compose(scope -> {
            if (!canManageDept(actor, scope, deptId)) {
                throw ApiException.forbidden();
            }
            return first(conn, "SELECT id, enabled FROM sys_dept WHERE id=? FOR SHARE", deptId).compose(deptRow -> {
                if (deptRow == null) throw ApiException.missing();
                if (!Boolean.TRUE.equals(deptRow.getBoolean("enabled"))) {
                    throw ApiException.invalid("deptId", "Target department is disabled");
                }
                return sql(conn, """
                        INSERT INTO gw_project
                            (project_code, name, dept_id, description, monthly_budget_nano_usd, max_concurrent_requests,
                             status, created_by, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                        """, projectCode, name, deptId, description, monthlyBudget, maxConcurrentRequests, scope.userId())
                        .recover(failure -> conflict(failure, 1062, "Project code already exists"))
                        .compose(insert -> requireRow(conn, """
                                SELECT p.*, d.name AS dept_name
                                FROM gw_project p LEFT JOIN sys_dept d ON d.id = p.dept_id
                                WHERE p.id=?
                                """, insert.property(MySQLClient.LAST_INSERTED_ID)))
                        .map(GwProjects::view);
            });
        })).compose(project -> epochs.changed("project:create").map(project));
    }

    Future<JsonObject> update(RoutingContext ctx) {
        long projectId = id(ctx.pathParam("projectId"), "projectId");
        JsonObject body = body(ctx);
        if (body.isEmpty()) {
            throw ApiException.invalid("body", "At least one updatable property must be provided");
        }
        if (body.containsKey("projectCode")) {
            throw ApiException.invalid("projectCode", "projectCode is immutable");
        }
        if (body.containsKey("deptId")) {
            throw ApiException.invalid("deptId", "deptId is immutable");
        }
        String newName = null;
        if (body.containsKey("name")) {
            String rawName = body.getString("name");
            if (rawName == null || rawName.isBlank()) {
                throw ApiException.invalid("name", "Project name must not be blank");
            }
            newName = rawName.trim();
        }
        Long newBudget = null;
        if (body.containsKey("monthlyBudgetNanoUsd")) {
            newBudget = amount(body, "monthlyBudgetNanoUsd");
            if (newBudget == null || newBudget < 0) {
                throw ApiException.invalid("monthlyBudgetNanoUsd", "monthlyBudgetNanoUsd must be a non-negative integer string");
            }
        }
        String newStatus = null;
        if (body.containsKey("status")) {
            newStatus = body.getString("status");
            if (!"ACTIVE".equals(newStatus) && !"ARCHIVED".equals(newStatus)) {
                throw ApiException.invalid("status", "status must be ACTIVE or ARCHIVED");
            }
        }
        Integer newMaxRequests = GwKeyPolicy.concurrentRequests(body, "");
        boolean hasMaxRequests = body.containsKey("maxConcurrentRequests");
        final String resolvedName = newName;
        final Long resolvedBudget = newBudget;
        final String resolvedStatus = newStatus;
        final boolean hasDescription = body.containsKey("description");
        final String resolvedDescription = hasDescription ? body.getString("description") : null;
        Actor actor = actor(ctx);

        return pool.withTransaction(conn -> GwScope.keys(conn, actor).compose(scope ->
                requireRow(conn, "SELECT * FROM gw_project WHERE id=? FOR UPDATE", projectId).compose(row -> {
                    if (!canManageDept(actor, scope, row.getLong("dept_id"))) {
                        throw ApiException.forbidden();
                    }
                    String name = resolvedName != null ? resolvedName : row.getString("name");
                    String description = hasDescription ? resolvedDescription : row.getString("description");
                    long budget = resolvedBudget != null ? resolvedBudget : row.getLong("monthly_budget_nano_usd");
                    String status = resolvedStatus != null ? resolvedStatus : row.getString("status");
                    Integer maxRequests = hasMaxRequests ? newMaxRequests : row.getInteger("max_concurrent_requests");
                    return sql(conn, """
                            UPDATE gw_project
                            SET name=?, description=?, monthly_budget_nano_usd=?, status=?, max_concurrent_requests=?,
                                updated_at=UTC_TIMESTAMP(3)
                            WHERE id=?
                            """, name, description, budget, status, maxRequests, projectId)
                            .compose(ignored -> requireRow(conn, """
                                    SELECT p.*, d.name AS dept_name
                                    FROM gw_project p LEFT JOIN sys_dept d ON d.id = p.dept_id
                                    WHERE p.id=?
                                    """, projectId))
                            .map(GwProjects::view);
                }))).compose(project -> epochs.changed("project:update").map(project));
    }

    Future<Void> delete(RoutingContext ctx) {
        long projectId = id(ctx.pathParam("projectId"), "projectId");
        Actor actor = actor(ctx);

        return pool.withTransaction(conn -> GwScope.keys(conn, actor).compose(scope ->
                requireRow(conn, "SELECT * FROM gw_project WHERE id=? FOR UPDATE", projectId).compose(row -> {
                    if (!canManageDept(actor, scope, row.getLong("dept_id"))) {
                        throw ApiException.forbidden();
                    }
                    String projectCode = row.getString("project_code");
                    return requireRow(conn, """
                            SELECT
                              EXISTS(SELECT 1 FROM gw_virtual_key WHERE project_code=?)
                              OR EXISTS(SELECT 1 FROM gw_usage_log WHERE project_code=?)
                              OR EXISTS(SELECT 1 FROM gw_media_job WHERE project_code=?)
                              OR EXISTS(SELECT 1 FROM gw_alert_rule WHERE project_code=?) AS in_use
                            """, projectCode, projectCode, projectCode, projectCode).compose(ref -> {
                        if (((Number) ref.getValue("in_use")).longValue() > 0) {
                            throw ApiException.conflict(
                                    "Project is referenced by existing virtual keys, usage logs, media jobs, or alert rules; archive it (ARCHIVED) instead");
                        }
                        return deleted(sql(conn, "DELETE FROM gw_project WHERE id=?", projectId));
                    });
                }))).compose(ignored -> epochs.changed("project:delete").mapEmpty());
    }

    private static void filterReadable(Actor actor, GwScope scope, Filter filter) {
        if (scope.kind() == DataScope.ALL) return;
        if (scope.kind() == DataScope.SELF) {
            if (actor.deptId() == null) {
                filter.where("1=0");
            } else {
                filter.where("p.dept_id=?", id(actor.deptId(), "deptId"));
            }
            return;
        }
        scope.filterDepartments(filter, "p.dept_id");
    }

    private static boolean canManageDept(Actor actor, GwScope scope, long deptId) {
        if (scope.kind() == DataScope.ALL) return true;
        if (scope.kind() == DataScope.SELF) {
            return actor.deptId() != null && Long.toString(deptId).equals(actor.deptId());
        }
        return scope.seesDepartment(deptId);
    }

    private static JsonObject view(Row row) {
        Long createdBy = row.getLong("created_by");
        return timestamps(row, new JsonObject()
                .put("id", Long.toString(row.getLong("id")))
                .put("projectCode", row.getString("project_code"))
                .put("name", row.getString("name"))
                .put("deptId", Long.toString(row.getLong("dept_id")))
                .put("deptName", row.getString("dept_name"))
                .put("description", row.getString("description"))
                .put("monthlyBudgetNanoUsd", stringAmount(row, "monthly_budget_nano_usd"))
                .put("status", row.getString("status"))
                .put("maxConcurrentRequests", row.getInteger("max_concurrent_requests"))
                .put("createdBy", createdBy == null ? null : Long.toString(createdBy)));
    }
}
