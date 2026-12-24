package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwKeys {
    private static final String FIELDS = """
            name=?,allowed_models_json=?,rpm_limit=?,tpm_limit=?,max_concurrent_jobs=?,
            monthly_quota_nano_usd=?,total_quota_nano_usd=?,expires_at=?,project_code=?,
            allow_project_override=?,allowed_route_types_json=?,allowed_cidrs_json=?,max_concurrent_requests=?,updated_at=UTC_TIMESTAMP(3)
            """;
    static final String CLEAR_SECONDARY = "secondary_key_hash=NULL,secondary_key_prefix=NULL,secondary_key_expires_at=NULL";
    private final Pool pool;
    private final GwEpochService epochs;
    private final GwSpendCacheRehydrator rehydrator;
    private final VirtualKeyCodec codec = new VirtualKeyCodec();

    GwKeys(Pool pool, GwEpochService epochs, GwSpendCacheRehydrator rehydrator) {
        this.pool = pool;
        this.epochs = epochs;
        this.rehydrator = rehydrator;
    }

    Future<JsonObject> list(RoutingContext ctx) {
        var page = page(ctx);
        return GwScope.keys(pool, actor(ctx)).compose(scope -> {
            var filter = new Filter().keyword("name LIKE ? ESCAPE '!'", page.keyword());
            scope.filterKeys(filter);
            if (page.filter("deptId") instanceof String dept) filter.where("dept_id=?", id(dept, "deptId"));
            if (page.filter("projectCode") instanceof String projectCode) filter.where("project_code=?", projectCode);
            return filter.pageBatch(pool, page, "gw_virtual_key", "id", this::views);
        });
    }

    Future<JsonObject> get(RoutingContext ctx) {
        return GwScope.keys(pool, actor(ctx)).compose(scope -> key(pool, id(ctx), scope, false)).compose(this::view);
    }

    Future<JsonObject> create(RoutingContext ctx) {
        JsonObject body = body(ctx);
        var config = Config.from(body);
        String type = body.getString("keyType");
        long owner = id(body.getString("ownerUserId"), "ownerUserId");
        long dept = id(body.getString("deptId"), "deptId");
        var issued = codec.issue();
        return pool.withTransaction(conn -> GwScope.keys(conn, actor(ctx)).compose(scope -> {
            if (!scope.managesKey(type, owner, dept)) throw ApiException.forbidden();
            return requireRow(conn, "SELECT id FROM sys_dept WHERE id=? FOR SHARE", dept)
                    .compose(ignored -> activeOwnerDept(conn, owner))
                    .compose(ownerDept -> {
                        if (type.equals("PERSONAL")) requireSameDepartment(ownerDept, dept);
                        else if (scope.kind() != DataScope.ALL && (ownerDept == null || !scope.seesDepartment(ownerDept)))
                            throw ApiException.forbidden();
                        return enforceTemplate(conn, scope, dept, config);
                    })
                    .compose(ignored -> lockModels(conn, config.models()))
                    .compose(ignored -> validateProject(conn, config.projectCode(), dept))
                    .compose(ignored -> {
                        var fields = new ArrayList<>(Arrays.asList(config.params(null)));
                        fields.addAll(java.util.List.of(type, owner, dept, issued.hash(), issued.masked(), scope.userId()));
                        return sql(conn, "INSERT INTO gw_virtual_key SET " + FIELDS + """
                                ,key_type=?,owner_user_id=?,dept_id=?,key_hash=?,key_prefix=?,created_by=?,created_at=UTC_TIMESTAMP(3)
                                """, fields.toArray());
                    }).compose(insert -> key(conn, insert.property(MySQLClient.LAST_INSERTED_ID), scope, false));
        })).compose(row -> epochs.changed("key:create").map(basicView(row)
                .put("currentMonthUsedNanoUsd", "0").put("totalUsedNanoUsd", "0").put("plaintextKey", issued.plaintext())));
    }

    Future<JsonObject> update(RoutingContext ctx) {
        var config = Config.from(body(ctx));
        return pool.withTransaction(conn -> GwScope.keys(conn, actor(ctx)).compose(scope ->
                lockModels(conn, config.models())
                        .compose(ignored -> key(conn, id(ctx), scope, true))
                        .compose(row -> {
                            long dept = row.getLong("dept_id");
                            Future<Long> templateDept = scope.kind() == DataScope.SELF
                                    ? activeOwnerDept(conn, scope.userId()) : Future.succeededFuture(dept);
                            return templateDept.compose(current -> enforceTemplate(conn, scope, current, config))
                                    .compose(ignored -> validateProject(conn, config.projectCode(), dept))
                                    .compose(ignored -> {
                                        var fields = new ArrayList<>(Arrays.asList(config.params(row)));
                                        fields.add(id(ctx));
                                        return sql(conn, "UPDATE gw_virtual_key SET " + FIELDS + " WHERE id=?", fields.toArray());
                                    });
                        }).compose(ignored -> key(conn, id(ctx), scope, false))))
                .compose(row -> epochs.changed("key:update").compose(ignored -> view(row)));
    }

    Future<Void> delete(RoutingContext ctx) {
        return mutate(ctx, (conn, row, scope) -> {
            if (status(row).equals("ACTIVE")) throw ApiException.conflict("Only revoked or expired keys may be deleted");
            return deleted(sql(conn, "DELETE FROM gw_virtual_key WHERE id=?", id(ctx)));
        }).compose(ignored -> epochs.changed("key:delete").mapEmpty());
    }

    Future<JsonObject> rotate(RoutingContext ctx) {
        Integer requestedGrace = GwKeyPolicy.integer(body(ctx), "gracePeriodSeconds", "", 0, 604800);
        int grace = requestedGrace == null ? 0 : requestedGrace;
        var issued = codec.issue();
        return mutate(ctx, (conn, row, scope) -> {
            if (!status(row).equals("ACTIVE")) throw ApiException.conflict("Only active keys may be rotated");
            return rehydrator.ensureKeySpend(conn, row.getLong("id"), month()).compose(spend -> {
                LocalDateTime expires = grace == 0 ? null : LocalDateTime.ofInstant(Instant.now().plusSeconds(grace), ZoneOffset.UTC);
                return sql(conn, """
                        UPDATE gw_virtual_key SET key_hash=?,key_prefix=?,secondary_key_hash=?,secondary_key_prefix=?,
                            secondary_key_expires_at=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                        """, issued.hash(), issued.masked(), grace == 0 ? null : row.getString("key_hash"),
                        grace == 0 ? null : row.getString("key_prefix"), expires, id(ctx))
                        .compose(ignored -> key(conn, id(ctx), scope, false))
                        .map(updated -> new Rotation(updated, spend));
            });
        }).compose(rotation -> epochs.changed("key:rotate").map(ignored -> basicView(rotation.row())
                .put("currentMonthUsedNanoUsd", rotation.spend().currentMonthUsedNanoUsd())
                .put("totalUsedNanoUsd", rotation.spend().totalUsedNanoUsd())
                .put("plaintextKey", issued.plaintext())));
    }

    private record Rotation(Row row, GwSpendCacheRehydrator.KeySpend spend) {}

    Future<JsonObject> revokeSecondary(RoutingContext ctx) {
        return change(ctx, "revoke-secondary", (conn, row, scope) -> {
            if ("REVOKED".equals(row.getString("status"))) throw ApiException.conflict("Key is revoked");
            if (secondaryCleared(row)) return Future.succeededFuture();
            return sql(conn, "UPDATE gw_virtual_key SET " + CLEAR_SECONDARY + ",updated_at=UTC_TIMESTAMP(3) WHERE id=?",
                    id(ctx)).mapEmpty();
        });
    }

    Future<JsonObject> revoke(RoutingContext ctx) {
        return change(ctx, "revoke", (conn, row, scope) -> {
            if ("REVOKED".equals(row.getString("status")) && secondaryCleared(row))
                return Future.succeededFuture();
            return sql(conn, "UPDATE gw_virtual_key SET status='REVOKED'," + CLEAR_SECONDARY
                    + ",updated_at=UTC_TIMESTAMP(3) WHERE id=?", id(ctx)).mapEmpty();
        });
    }

    private static boolean secondaryCleared(Row row) {
        return row.getString("secondary_key_hash") == null && row.getString("secondary_key_prefix") == null
                && row.getValue("secondary_key_expires_at") == null;
    }

    Future<JsonObject> transfer(RoutingContext ctx) {
        long owner = id(body(ctx).getString("ownerUserId"), "ownerUserId");
        return change(ctx, "transfer", (conn, row, scope) -> {
            if (!row.getString("key_type").equals("SERVICE")) throw ApiException.conflict("Only SERVICE keys may be transferred");
            return activeOwnerDept(conn, owner).compose(ownerDept -> {
                long deptId = row.getLong("dept_id");
                requireSameDepartment(ownerDept, deptId);
                String currentProject = row.getString("project_code");
                Future<String> nextProject = currentProject == null || currentProject.isEmpty()
                        ? Future.succeededFuture("")
                        : first(conn, "SELECT dept_id FROM gw_project WHERE project_code=? FOR SHARE", currentProject)
                                .map(p -> p != null && p.getLong("dept_id") == ownerDept ? currentProject : "");
                return nextProject.compose(projectCode -> sql(conn,
                        "UPDATE gw_virtual_key SET owner_user_id=?,project_code=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?",
                        owner, projectCode, id(ctx)));
            }).mapEmpty();
        });
    }

    private Future<JsonObject> change(RoutingContext ctx, String action, KeyMutation<Void> write) {
        return mutate(ctx, action.equals("transfer"), (conn, row, scope) -> write.apply(conn, row, scope)
                .compose(ignored -> key(conn, id(ctx), scope, false)))
                .compose(row -> epochs.changed("key:" + action).compose(ignored -> view(row)));
    }

    @FunctionalInterface
    private interface KeyMutation<T> {
        Future<T> apply(SqlClient conn, Row row, GwScope scope);
    }

    private <T> Future<T> mutate(RoutingContext ctx, KeyMutation<T> write) {
        return mutate(ctx, false, write);
    }

    private <T> Future<T> mutate(RoutingContext ctx, boolean transfer, KeyMutation<T> write) {
        return pool.withTransaction(conn -> GwScope.keys(conn, actor(ctx)).compose(scope -> {
            if (scope.kind() == DataScope.SELF && transfer) throw ApiException.forbidden();
            return key(conn, id(ctx), scope, true).compose(row -> write.apply(conn, row, scope));
        }));
    }

    private static Future<Row> key(SqlClient db, long id, GwScope scope, boolean lock) {
        return requireRow(db, "SELECT * FROM gw_virtual_key WHERE id=?" + (lock ? " FOR UPDATE" : ""), id)
                .map(row -> {
                    scope.requireKey(row);
                    return row;
                });
    }

    private static Future<Long> activeOwnerDept(SqlClient conn, long user) {
        return first(conn, """
                SELECT dept_id FROM sys_user WHERE id=? AND enabled=1 AND deleted_at IS NULL FOR SHARE
                """, user).map(row -> {
            if (row == null) throw ApiException.invalid("ownerUserId", "Owner must be an active user");
            return row.getLong("dept_id");
        });
    }

    private static void requireSameDepartment(Long ownerDept, long keyDept) {
        if (ownerDept == null || ownerDept != keyDept)
            throw ApiException.invalid("ownerUserId", "Owner must belong to the key's department");
    }

    private static Future<Void> enforceTemplate(SqlClient conn, GwScope scope, Long dept, Config config) {
        if (scope.kind() != DataScope.SELF) return Future.succeededFuture();
        return GwKeyTemplates.effective(conn, dept, true).map(template -> {
            template.check(config.monthly(), config.rpm(), config.tpm(), config.concurrentJobs());
            return null;
        });
    }

    private static Future<Void> lockModels(SqlClient conn, JsonArray models) {
        if (models.isEmpty()) return Future.succeededFuture();
        String marks = String.join(",", java.util.Collections.nCopies(models.size(), "?"));
        return sql(conn, "SELECT id FROM gw_model_route WHERE model_code IN (" + marks + ") ORDER BY model_code FOR SHARE",
                models.getList().toArray()).mapEmpty();
    }

    private static Future<Void> validateProject(SqlClient conn, String projectCode, long deptId) {
        if (projectCode == null || projectCode.isEmpty()) return Future.succeededFuture();
        return first(conn, "SELECT dept_id, status FROM gw_project WHERE project_code=? FOR SHARE", projectCode)
                .map(row -> {
                    if (row == null) throw ApiException.invalid("projectCode", "Project does not exist");
                    if (!"ACTIVE".equals(row.getString("status")))
                        throw ApiException.invalid("projectCode", "Project is not ACTIVE");
                    if (row.getLong("dept_id") != deptId)
                        throw ApiException.invalid("projectCode", "Project does not belong to the key's department");
                    return null;
                });
    }

    private record Config(String name, JsonArray models, Integer rpm, Integer tpm, Integer concurrentJobs,
                          Long monthly, Long total, LocalDateTime expires,
                          String projectCode, boolean allowProjectOverride, GwKeyPolicy policy,
                          boolean hasRouteTypes, boolean hasCidrs, boolean hasMaxConcurrentRequests) {
        static Config from(JsonObject body) {
            String expires = body.getString("expiresAt");
            LocalDateTime date = expires == null ? null : LocalDateTime.ofInstant(Instant.parse(expires), ZoneOffset.UTC);
            if (date != null && (date.getYear() < 1000 || date.getYear() > 9999))
                throw ApiException.invalid("expiresAt", "Timestamp is outside the supported range");
            String rawProject = body.getString("projectCode");
            String projectCode = rawProject == null || rawProject.isBlank() ? "" : rawProject.trim();
            boolean allowOverride = Boolean.TRUE.equals(body.getBoolean("allowProjectOverride"));
            return new Config(body.getString("name"), body.getJsonArray("allowedModels"), body.getInteger("rpmLimit"),
                    body.getInteger("tpmLimit"), body.getInteger("maxConcurrentJobs"), amount(body, "monthlyQuotaNanoUsd"),
                    amount(body, "totalQuotaNanoUsd"), date, projectCode, allowOverride, GwKeyPolicy.read(body, ""),
                    body.containsKey("allowedRouteTypes"), body.containsKey("allowedCidrs"),
                    body.containsKey("maxConcurrentRequests"));
        }

        Object[] params(Row previous) {
            var routeTypes = previous == null || hasRouteTypes ? policy.routeTypes() : previous.getJsonArray("allowed_route_types_json");
            var cidrs = previous == null || hasCidrs ? policy.cidrs() : previous.getJsonArray("allowed_cidrs_json");
            var maxRequests = previous == null || hasMaxConcurrentRequests
                    ? policy.maxConcurrentRequests() : previous.getInteger("max_concurrent_requests");
            return new Object[]{name, models, rpm, tpm, concurrentJobs, monthly, total, expires,
                    projectCode, allowProjectOverride ? 1 : 0, routeTypes, cidrs, maxRequests};
        }
    }

    private Future<java.util.List<JsonObject>> views(java.util.List<Row> rows) {
        if (rows.isEmpty()) return Future.succeededFuture(java.util.List.of());
        var keyIds = rows.stream().map(row -> row.getLong("id")).toList();
        return rehydrator.ensureKeySpends(keyIds, month()).map(spends -> rows.stream().map(row -> {
            var spend = spends.get(row.getLong("id"));
            return basicView(row)
                    .put("currentMonthUsedNanoUsd", spend == null ? "0" : spend.currentMonthUsedNanoUsd())
                    .put("totalUsedNanoUsd", spend == null ? "0" : spend.totalUsedNanoUsd());
        }).toList());
    }

    private Future<JsonObject> view(Row row) {
        return rehydrator.ensureKeySpend(row.getLong("id"), month()).map(spend -> basicView(row)
                .put("currentMonthUsedNanoUsd", spend.currentMonthUsedNanoUsd())
                .put("totalUsedNanoUsd", spend.totalUsedNanoUsd()));
    }

    private static String status(Row row) {
        if (!row.getString("status").equals("ACTIVE")) return "REVOKED";
        LocalDateTime expiry = row.getLocalDateTime("expires_at");
        return expiry != null && !expiry.isAfter(LocalDateTime.now(ZoneOffset.UTC)) ? "EXPIRED" : "ACTIVE";
    }

    private static JsonObject basicView(Row row) {
        String projectCode = row.getString("project_code");
        LocalDateTime secondaryExpiry = row.getLocalDateTime("secondary_key_expires_at");
        boolean secondaryActive = row.getString("secondary_key_hash") != null && secondaryExpiry != null
                && Instant.now().isBefore(secondaryExpiry.toInstant(ZoneOffset.UTC));
        return timestamps(row, new JsonObject().put("id", Long.toString(row.getLong("id")))
                .put("keyType", row.getString("key_type")).put("ownerUserId", Long.toString(row.getLong("owner_user_id")))
                .put("deptId", Long.toString(row.getLong("dept_id"))).put("name", row.getString("name"))
                .put("allowedModels", row.getJsonArray("allowed_models_json"))
                .put("allowedRouteTypes", row.getJsonArray("allowed_route_types_json"))
                .put("allowedCidrs", row.getJsonArray("allowed_cidrs_json"))
                .put("maxConcurrentRequests", row.getInteger("max_concurrent_requests"))
                .put("secondaryKeyPrefix", row.getString("secondary_key_prefix"))
                .put("secondaryKeyExpiresAt", timestamp(row, "secondary_key_expires_at"))
                .put("secondaryKeyActive", secondaryActive)
                .put("rpmLimit", row.getInteger("rpm_limit")).put("tpmLimit", row.getInteger("tpm_limit"))
                .put("maxConcurrentJobs", row.getInteger("max_concurrent_jobs"))
                .put("monthlyQuotaNanoUsd", stringAmount(row, "monthly_quota_nano_usd"))
                .put("totalQuotaNanoUsd", stringAmount(row, "total_quota_nano_usd"))
                .put("expiresAt", timestamp(row, "expires_at")).put("status", status(row)).put("keyPrefix", row.getString("key_prefix"))
                .put("projectCode", projectCode == null || projectCode.isEmpty() ? null : projectCode)
                .put("allowProjectOverride", Boolean.TRUE.equals(row.getBoolean("allow_project_override"))));
    }
}
