package io.adminplatform.extension.gateway;

import io.adminplatform.api.Actor;
import io.adminplatform.api.ApiException;
import io.adminplatform.api.DataScope;
import io.adminplatform.api.PageQuery;
import io.adminplatform.infra.RedisScriptExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlClient;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwApprovals {
    private static final String REVIEW_PERMISSION = "gw:approval:review";
    private static final String LOCK_TTL_MS = "15000";
    private static final char[] CODE_ALPHABET = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();
    private static final DateTimeFormatter REQ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final Pool pool;
    private final Redis redis;
    private final RedisScriptExecutor scripts;
    private final GwEpochService epochs;
    private final GwLedgerBridge ledger;
    private final VirtualKeyCodec codec = new VirtualKeyCodec();
    private final SecureRandom random = new SecureRandom();

    GwApprovals(Pool pool, Redis redis, String redisPrefix, GwEpochService epochs, GwLedgerBridge ledger) {
        this(pool, redis, new RedisScriptExecutor(redis, redisPrefix), epochs, ledger);
    }

    GwApprovals(Pool pool, Redis redis, RedisScriptExecutor scripts, GwEpochService epochs, GwLedgerBridge ledger) {
        this.pool = pool;
        this.redis = redis;
        this.scripts = scripts;
        this.epochs = epochs;
        this.ledger = ledger;
    }

    Future<JsonObject> list(RoutingContext ctx) {
        Map<String, Object> params = ctx.get("parameters");
        long pageNum = ((Number) params.getOrDefault("page", 1)).longValue();
        int pageSize = ((Number) params.getOrDefault("size", 20)).intValue();
        PageQuery page = new PageQuery(pageNum, pageSize, null, null, params);
        Actor actor = actor(ctx);
        String scopeFilter = (String) params.getOrDefault("scope", "MINE");
        String status = (String) params.get("status");
        String requestType = (String) params.get("requestType");
        String deptFilter = (String) params.get("deptId");
        boolean canReview = actor.permits(REVIEW_PERMISSION);

        return GwScope.keys(pool, actor).compose(scope -> {
            var filter = new Filter();
            switch (scopeFilter) {
                case "MINE" -> filter.where("applicant_user_id=?", scope.userId());
                case "PENDING_REVIEW" -> {
                    if (!canReview) throw ApiException.forbidden();
                    filter.where("status='PENDING'");
                    if (scope.kind() == DataScope.SELF) {
                        filter.where("1=0");
                    } else {
                        scope.filterDepartments(filter, "dept_id");
                    }
                }
                case "ALL" -> {
                    if (!canReview || scope.kind() == DataScope.SELF) {
                        filter.where("applicant_user_id=?", scope.userId());
                    } else if (scope.kind() != DataScope.ALL) {
                        if (scope.departments().isEmpty()) {
                            filter.where("applicant_user_id=?", scope.userId());
                        } else {
                            String marks = String.join(",", java.util.Collections.nCopies(scope.departments().size(), "?"));
                            Object[] args = new Object[1 + scope.departments().size()];
                            args[0] = scope.userId();
                            int idx = 1;
                            for (Long d : scope.departments()) args[idx++] = d;
                            filter.where("(applicant_user_id=? OR dept_id IN (" + marks + "))", args);
                        }
                    }
                }
                default -> throw ApiException.invalid("scope", "Unsupported approval scope");
            }
            if (status != null) filter.where("status=?", status);
            if (requestType != null) filter.where("request_type=?", requestType);
            if (deptFilter != null) filter.where("dept_id=?", id(deptFilter, "deptId"));
            return filter.page(pool, page, "gw_approval_request", "created_at DESC, id DESC",
                    row -> Future.succeededFuture(view(row)));
        });
    }

    Future<JsonObject> get(RoutingContext ctx) {
        long approvalId = id(ctx.pathParam("approvalId"), "approvalId");
        Actor actor = actor(ctx);
        boolean canReview = actor.permits(REVIEW_PERMISSION);
        return pool.withTransaction(conn -> GwScope.keys(conn, actor)
                .compose(scope -> requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=?", approvalId)
                        .map(row -> {
                            boolean isApplicant = row.getLong("applicant_user_id") == scope.userId();
                            boolean reviewerVisible = canReview && scope.kind() != DataScope.SELF
                                    && scope.seesDepartment(row.getLong("dept_id"));
                            if (!isApplicant && !reviewerVisible) throw ApiException.forbidden();
                            return view(row);
                        })));
    }

    Future<JsonObject> create(RoutingContext ctx) {
        JsonObject body = body(ctx);
        String requestType = body.getString("requestType");
        long deptId = id(body.getString("deptId"), "deptId");
        String reason = body.getString("reason");
        if (reason == null || reason.isBlank()) {
            throw ApiException.invalid("reason", "Reason must not be blank");
        }
        String trimmedReason = reason.trim();
        JsonObject payload = body.getJsonObject("payload");
        String targetKeyRaw = body.getString("targetKeyId");
        Long targetKeyId = targetKeyRaw == null ? null : id(targetKeyRaw, "targetKeyId");
        Actor actor = actor(ctx);
        String requestNo = nextRequestNo();

        return pool.withTransaction(conn -> GwScope.keys(conn, actor)
                .compose(scope -> validateCreate(conn, actor, scope, requestType, deptId, targetKeyId, payload)
                        .compose(normalizedPayload -> sql(conn, """
                                INSERT INTO gw_approval_request
                                    (request_no, request_type, status, applicant_user_id, dept_id, target_key_id,
                                     payload_json, reason, created_at, updated_at)
                                VALUES (?, ?, 'PENDING', ?, ?, ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                                """, requestNo, requestType, scope.userId(), deptId, targetKeyId,
                                normalizedPayload, trimmedReason)))
                .compose(insert -> requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=?",
                        insert.property(MySQLClient.LAST_INSERTED_ID)))
                .map(GwApprovals::view));
    }

    Future<JsonObject> cancel(RoutingContext ctx) {
        long approvalId = id(ctx.pathParam("approvalId"), "approvalId");
        Actor actor = actor(ctx);
        long actorId = id(actor.id(), "applicantUserId");
        return withApprovalLock(approvalId, () -> pool.withTransaction(conn ->
                requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=? FOR UPDATE", approvalId)
                        .compose(row -> {
                            if (row.getLong("applicant_user_id") != actorId) throw ApiException.forbidden();
                            if (!"PENDING".equals(row.getString("status"))) {
                                throw ApiException.conflict("Only PENDING approval requests can be canceled");
                            }
                            return sql(conn, """
                                    UPDATE gw_approval_request
                                    SET status='CANCELED', updated_at=UTC_TIMESTAMP(3)
                                    WHERE id=? AND applicant_user_id=? AND status='PENDING'
                                    """, approvalId, actorId).compose(updated -> {
                                if (updated.rowCount() == 0) {
                                    throw ApiException.conflict("Only PENDING approval requests can be canceled");
                                }
                                return requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=?", approvalId)
                                        .map(GwApprovals::view);
                            });
                        })));
    }

    Future<JsonObject> reject(RoutingContext ctx) {
        long approvalId = id(ctx.pathParam("approvalId"), "approvalId");
        JsonObject body = body(ctx);
        String comment = body.getString("reviewComment");
        if (comment == null || comment.isBlank()) {
            throw ApiException.invalid("reviewComment", "Review comment must not be blank");
        }
        String trimmedComment = comment.trim();
        Actor actor = actor(ctx);
        return withApprovalLock(approvalId, () -> pool.withTransaction(conn -> GwScope.keys(conn, actor)
                .compose(scope -> requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=? FOR UPDATE", approvalId)
                        .compose(row -> {
                            if (scope.kind() == DataScope.SELF || !scope.seesDepartment(row.getLong("dept_id"))) {
                                throw ApiException.forbidden();
                            }
                            if (!"PENDING".equals(row.getString("status"))) {
                                throw ApiException.conflict("Approval request is no longer PENDING");
                            }
                            return sql(conn, """
                                    UPDATE gw_approval_request
                                    SET status='REJECTED', reviewer_user_id=?, review_comment=?,
                                        reviewed_at=UTC_TIMESTAMP(3), updated_at=UTC_TIMESTAMP(3)
                                    WHERE id=? AND status='PENDING'
                                    """, scope.userId(), trimmedComment, approvalId).compose(updated -> {
                                if (updated.rowCount() == 0) {
                                    throw ApiException.conflict("Approval request is no longer PENDING");
                                }
                                return requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=?", approvalId)
                                        .map(GwApprovals::view);
                            });
                        }))));
    }

    Future<JsonObject> approve(RoutingContext ctx) {
        long approvalId = id(ctx.pathParam("approvalId"), "approvalId");
        JsonObject body = body(ctx);
        String rawComment = body == null ? null : body.getString("reviewComment");
        if (rawComment != null && rawComment.isBlank()) {
            throw ApiException.invalid("reviewComment", "Review comment must not be blank");
        }
        String reviewComment = rawComment == null ? null : rawComment.trim();
        Actor actor = actor(ctx);

        return withApprovalLock(approvalId, () -> GwScope.keys(pool, actor)
                .compose(scope -> requireRow(pool, "SELECT * FROM gw_approval_request WHERE id=?", approvalId)
                        .compose(row -> {
                            if (scope.kind() == DataScope.SELF || !scope.seesDepartment(row.getLong("dept_id"))) {
                                throw ApiException.forbidden();
                            }
                            if (!"PENDING".equals(row.getString("status"))) {
                                throw ApiException.conflict("Approval request is no longer PENDING");
                            }
                            return switch (row.getString("request_type")) {
                                case "DEPT_BUDGET_TOP_UP" -> approveBudgetTopUp(row, scope.userId(), reviewComment);
                                case "KEY_QUOTA_ADJUST" -> approveKeyQuotaAdjust(approvalId, scope.userId(), reviewComment);
                                case "SERVICE_KEY_ISSUE" -> approveServiceKeyIssue(approvalId, scope.userId(), reviewComment);
                                default -> Future.failedFuture(ApiException.invalid("requestType", "Unsupported approval request type"));
                            };
                        })));
    }

    private Future<JsonObject> approveBudgetTopUp(Row snapshotRow, long reviewerId, String reviewComment) {
        long approvalId = snapshotRow.getLong("id");
        long deptId = snapshotRow.getLong("dept_id");
        String requestNo = snapshotRow.getString("request_no");
        JsonObject payload = snapshotRow.getJsonObject("payload_json");
        long amount = amount(payload, "amountNanoUsd", "payload/amountNanoUsd");
        if (amount <= 0) {
            return Future.failedFuture(ApiException.unprocessable("payload/amountNanoUsd", "VALIDATION_FAILED",
                    "Top-up amount must be positive"));
        }
        YearMonth billingMonth = month();
        String remark = truncate("Approval " + requestNo + (reviewComment == null ? "" : ": " + reviewComment), 255);

        return requireRow(pool, "SELECT id FROM sys_dept WHERE id=?", deptId)
                .compose(ignored -> requireRow(pool, "SELECT * FROM gw_approval_request WHERE id=?", approvalId))
                .compose(fresh -> {
                    if (!"PENDING".equals(fresh.getString("status"))) {
                        throw ApiException.conflict("Approval request is no longer PENDING");
                    }
                    // No MySQL transaction connection is held across GwLedgerBridge call (pool size 1-2 deadlock safety).
                    return ledger.topUpDeptBudget(deptId, billingMonth, amount, "approval:" + requestNo, remark);
                })
                .compose(txId -> {
                    JsonObject executionResult = new JsonObject()
                            .put("ledgerTransactionId", Long.toString(txId))
                            .put("billingMonth", billingMonth.toString())
                            .put("amountNanoUsd", Long.toString(amount));
                    return sql(pool, """
                            UPDATE gw_approval_request
                            SET status='APPROVED', reviewer_user_id=?, review_comment=?, reviewed_at=UTC_TIMESTAMP(3),
                                execution_result_json=?, updated_at=UTC_TIMESTAMP(3)
                            WHERE id=? AND status='PENDING'
                            """, reviewerId, reviewComment, executionResult, approvalId).compose(updated -> {
                        if (updated.rowCount() == 0) {
                            return Future.failedFuture(ApiException.conflict("Approval request is no longer PENDING"));
                        }
                        return epochs.changed("approval:dept-budget-top-up")
                                .compose(ignored -> requireRow(pool, "SELECT * FROM gw_approval_request WHERE id=?", approvalId))
                                .map(row -> new JsonObject().put("approval", view(row)));
                    });
                });
    }

    private Future<JsonObject> approveKeyQuotaAdjust(long approvalId, long reviewerId, String reviewComment) {
        return pool.withTransaction(conn ->
                requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=? FOR UPDATE", approvalId)
                        .compose(approvalRow -> {
                            if (!"PENDING".equals(approvalRow.getString("status"))) {
                                throw ApiException.conflict("Approval request is no longer PENDING");
                            }
                            Long targetKeyId = approvalRow.getLong("target_key_id");
                            if (targetKeyId == null) {
                                throw ApiException.unprocessable("targetKeyId", "VALIDATION_FAILED", "Target key is required");
                            }
                            JsonObject payload = approvalRow.getJsonObject("payload_json");
                            return requireRow(conn, "SELECT * FROM gw_virtual_key WHERE id=? FOR UPDATE", targetKeyId)
                                    .compose(keyRow -> {
                                        if ("REVOKED".equals(keyRow.getString("status"))) {
                                            throw ApiException.unprocessable("targetKeyId", "VALIDATION_FAILED",
                                                    "Revoked key cannot be adjusted");
                                        }
                                        Long oldMonthly = keyRow.getLong("monthly_quota_nano_usd");
                                        Long oldTotal = keyRow.getLong("total_quota_nano_usd");
                                        Long newMonthly = payload.containsKey("monthlyQuotaNanoUsd")
                                                ? amount(payload, "monthlyQuotaNanoUsd", "payload/monthlyQuotaNanoUsd")
                                                : oldMonthly;
                                        Long newTotal = payload.containsKey("totalQuotaNanoUsd")
                                                ? amount(payload, "totalQuotaNanoUsd", "payload/totalQuotaNanoUsd")
                                                : oldTotal;

                                        JsonObject executionResult = new JsonObject()
                                                .put("targetKeyId", Long.toString(targetKeyId))
                                                .put("before", new JsonObject()
                                                        .put("monthlyQuotaNanoUsd", oldMonthly == null ? null : oldMonthly.toString())
                                                        .put("totalQuotaNanoUsd", oldTotal == null ? null : oldTotal.toString()))
                                                .put("after", new JsonObject()
                                                        .put("monthlyQuotaNanoUsd", newMonthly == null ? null : newMonthly.toString())
                                                        .put("totalQuotaNanoUsd", newTotal == null ? null : newTotal.toString()));

                                        return sql(conn, """
                                                UPDATE gw_virtual_key
                                                SET monthly_quota_nano_usd=?, total_quota_nano_usd=?, updated_at=UTC_TIMESTAMP(3)
                                                WHERE id=?
                                                """, newMonthly, newTotal, targetKeyId)
                                                .compose(ignored -> sql(conn, """
                                                        UPDATE gw_approval_request
                                                        SET status='APPROVED', reviewer_user_id=?, review_comment=?,
                                                            reviewed_at=UTC_TIMESTAMP(3), execution_result_json=?,
                                                            updated_at=UTC_TIMESTAMP(3)
                                                        WHERE id=? AND status='PENDING'
                                                        """, reviewerId, reviewComment, executionResult, approvalId))
                                                .compose(updated -> {
                                                    if (updated.rowCount() == 0) {
                                                        throw ApiException.conflict("Approval request is no longer PENDING");
                                                    }
                                                    return requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=?", approvalId)
                                                            .map(GwApprovals::view);
                                                });
                                    });
                        }))
                .compose(approvalJson -> epochs.changed("approval:key-quota-adjust")
                        .map(ignored -> new JsonObject().put("approval", approvalJson)));
    }

    private Future<JsonObject> approveServiceKeyIssue(long approvalId, long reviewerId, String reviewComment) {
        var issued = codec.issue();
        return pool.withTransaction(conn ->
                requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=? FOR UPDATE", approvalId)
                        .compose(approvalRow -> {
                            if (!"PENDING".equals(approvalRow.getString("status"))) {
                                throw ApiException.conflict("Approval request is no longer PENDING");
                            }
                            long deptId = approvalRow.getLong("dept_id");
                            JsonObject payload = approvalRow.getJsonObject("payload_json");
                            long ownerUserId = id(payload.getString("ownerUserId"), "payload/ownerUserId");
                            String name = payload.getString("name");
                            JsonArray allowedModels = payload.getJsonArray("allowedModels", new JsonArray());
                            var policy = GwKeyPolicy.read(payload, "payload/");
                            Integer rpmLimit = payload.getInteger("rpmLimit");
                            Integer tpmLimit = payload.getInteger("tpmLimit");
                            Integer maxConcurrentJobs = payload.getInteger("maxConcurrentJobs");
                            Long monthlyQuota = amount(payload, "monthlyQuotaNanoUsd", "payload/monthlyQuotaNanoUsd");
                            Long totalQuota = amount(payload, "totalQuotaNanoUsd", "payload/totalQuotaNanoUsd");
                            LocalDateTime expiresAt = parseExpiresAt(payload.getString("expiresAt"));
                            String rawProjectCode = payload.getString("projectCode");
                            String projectCode = rawProjectCode == null || rawProjectCode.isBlank() ? "" : rawProjectCode.trim();

                            return requireRow(conn, "SELECT id FROM sys_dept WHERE id=? FOR SHARE", deptId)
                                    .compose(ignored -> activeOwnerDept(conn, ownerUserId, "payload/ownerUserId"))
                                    .compose(ownerDept -> {
                                        if (ownerDept == null || ownerDept != deptId) {
                                            throw ApiException.unprocessable("payload/ownerUserId", "VALIDATION_FAILED",
                                                    "Owner must belong to the approval department");
                                        }
                                        return lockModels(conn, allowedModels);
                                    })
                                    .compose(ignored -> validateProject(conn, projectCode, deptId))
                                    .compose(ignored -> sql(conn, """
                                            INSERT INTO gw_virtual_key
                                                (name, key_type, key_hash, key_prefix, owner_user_id, dept_id,
                                                 project_code, allow_project_override,
                                                 allowed_models_json, allowed_route_types_json, allowed_cidrs_json,
                                                 max_concurrent_requests, rpm_limit, tpm_limit, max_concurrent_jobs,
                                                 monthly_quota_nano_usd, total_quota_nano_usd, expires_at,
                                                 status, created_by, created_at, updated_at)
                                            VALUES (?, 'SERVICE', ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?,
                                                    UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
                                            """, name, issued.hash(), issued.masked(), ownerUserId, deptId,
                                            projectCode, allowedModels, policy.routeTypes(), policy.cidrs(),
                                            policy.maxConcurrentRequests(), rpmLimit, tpmLimit, maxConcurrentJobs,
                                            monthlyQuota, totalQuota, expiresAt, reviewerId))
                                    .compose(insert -> {
                                        long issuedKeyId = insert.property(MySQLClient.LAST_INSERTED_ID);
                                        // Plaintext key MUST NEVER be persisted in execution_result_json.
                                        JsonObject executionResult = new JsonObject()
                                                .put("issuedKeyId", Long.toString(issuedKeyId))
                                                .put("issuedKeyPrefix", issued.masked());
                                        return sql(conn, """
                                                UPDATE gw_approval_request
                                                SET status='APPROVED', reviewer_user_id=?, review_comment=?,
                                                    reviewed_at=UTC_TIMESTAMP(3), execution_result_json=?,
                                                    updated_at=UTC_TIMESTAMP(3)
                                                WHERE id=? AND status='PENDING'
                                                """, reviewerId, reviewComment, executionResult, approvalId);
                                    })
                                    .compose(updated -> {
                                        if (updated.rowCount() == 0) {
                                            throw ApiException.conflict("Approval request is no longer PENDING");
                                        }
                                        return requireRow(conn, "SELECT * FROM gw_approval_request WHERE id=?", approvalId)
                                                .map(GwApprovals::view);
                                    });
                        }))
                .compose(approvalJson -> epochs.changed("approval:service-key-issue")
                        .map(ignored -> new JsonObject()
                                .put("approval", approvalJson)
                                .put("issuedPlaintextKey", issued.plaintext())));
    }

    private Future<JsonObject> validateCreate(SqlClient conn, Actor actor, GwScope scope,
                                              String requestType, long deptId, Long targetKeyId, JsonObject payload) {
        return requireRow(conn, "SELECT id FROM sys_dept WHERE id=? FOR SHARE", deptId).compose(ignored -> {
            if ("DEPT_BUDGET_TOP_UP".equals(requestType)) {
                if (!canApplyForDept(actor, scope, deptId)) throw ApiException.forbidden();
                long amt = amount(payload, "amountNanoUsd", "payload/amountNanoUsd");
                if (amt <= 0) {
                    throw ApiException.unprocessable("payload/amountNanoUsd", "VALIDATION_FAILED",
                            "Top-up amount must be positive");
                }
                return Future.succeededFuture(new JsonObject().put("amountNanoUsd", Long.toString(amt)));
            }
            if ("KEY_QUOTA_ADJUST".equals(requestType)) {
                if (targetKeyId == null) {
                    throw ApiException.invalid("targetKeyId", "Target key is required");
                }
                return requireRow(conn, "SELECT * FROM gw_virtual_key WHERE id=? FOR SHARE", targetKeyId).map(keyRow -> {
                    long keyDept = keyRow.getLong("dept_id");
                    long keyOwner = keyRow.getLong("owner_user_id");
                    if (keyDept != deptId) {
                        throw ApiException.unprocessable("deptId", "VALIDATION_FAILED",
                                "Department does not match target key");
                    }
                    boolean ownerSelf = keyOwner == scope.userId();
                    boolean deptManaged = scope.kind() != DataScope.SELF && scope.seesDepartment(keyDept);
                    if (!ownerSelf && !deptManaged) throw ApiException.forbidden();
                    if ("REVOKED".equals(keyRow.getString("status"))) {
                        throw ApiException.unprocessable("targetKeyId", "VALIDATION_FAILED",
                                "Revoked key cannot be adjusted");
                    }
                    if (!payload.containsKey("monthlyQuotaNanoUsd") && !payload.containsKey("totalQuotaNanoUsd")) {
                        throw ApiException.invalid("payload", "At least one quota field must be provided");
                    }
                    var normalized = new JsonObject();
                    if (payload.containsKey("monthlyQuotaNanoUsd")) {
                        Long monthly = amount(payload, "monthlyQuotaNanoUsd", "payload/monthlyQuotaNanoUsd");
                        normalized.put("monthlyQuotaNanoUsd", monthly == null ? null : Long.toString(monthly));
                    }
                    if (payload.containsKey("totalQuotaNanoUsd")) {
                        Long total = amount(payload, "totalQuotaNanoUsd", "payload/totalQuotaNanoUsd");
                        normalized.put("totalQuotaNanoUsd", total == null ? null : Long.toString(total));
                    }
                    return normalized;
                });
            }
            if ("SERVICE_KEY_ISSUE".equals(requestType)) {
                if (!canApplyForDept(actor, scope, deptId)) throw ApiException.forbidden();
                long ownerUserId = id(payload.getString("ownerUserId"), "payload/ownerUserId");
                String name = payload.getString("name");
                if (name == null || name.isBlank()) {
                    throw ApiException.invalid("payload/name", "Key name must not be blank");
                }
                JsonArray allowedModels = payload.getJsonArray("allowedModels", new JsonArray());
                var policy = GwKeyPolicy.read(payload, "payload/");
                Integer rpmLimit = payload.getInteger("rpmLimit");
                Integer tpmLimit = payload.getInteger("tpmLimit");
                Integer maxConcurrentJobs = payload.getInteger("maxConcurrentJobs");
                Long monthlyQuota = amount(payload, "monthlyQuotaNanoUsd", "payload/monthlyQuotaNanoUsd");
                Long totalQuota = amount(payload, "totalQuotaNanoUsd", "payload/totalQuotaNanoUsd");
                LocalDateTime expiresAt = parseExpiresAt(payload.getString("expiresAt"));
                if (expiresAt != null && !expiresAt.isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
                    throw ApiException.unprocessable("payload/expiresAt", "VALIDATION_FAILED",
                            "Expiration timestamp must be in the future");
                }
                String rawProjectCode = payload.getString("projectCode");
                String projectCode = rawProjectCode == null || rawProjectCode.isBlank() ? null : rawProjectCode.trim();
                return activeOwnerDept(conn, ownerUserId, "payload/ownerUserId").compose(ownerDept -> {
                    if (ownerDept == null || ownerDept != deptId) {
                        throw ApiException.unprocessable("payload/ownerUserId", "VALIDATION_FAILED",
                                "Owner must belong to the target department");
                    }
                    return lockModels(conn, allowedModels);
                }).compose(modelsOk -> validateProject(conn, projectCode, deptId))
                        .map(v -> new JsonObject()
                                .put("ownerUserId", Long.toString(ownerUserId))
                                .put("name", name.trim())
                                .put("allowedModels", allowedModels)
                                .put("allowedRouteTypes", policy.routeTypes())
                                .put("allowedCidrs", policy.cidrs())
                                .put("maxConcurrentRequests", policy.maxConcurrentRequests())
                                .put("rpmLimit", rpmLimit)
                                .put("tpmLimit", tpmLimit)
                                .put("maxConcurrentJobs", maxConcurrentJobs)
                                .put("monthlyQuotaNanoUsd", monthlyQuota == null ? null : Long.toString(monthlyQuota))
                                .put("totalQuotaNanoUsd", totalQuota == null ? null : Long.toString(totalQuota))
                                .put("expiresAt", payload.getString("expiresAt"))
                                .put("projectCode", projectCode));
            }
            throw ApiException.invalid("requestType", "Unsupported approval request type");
        });
    }

    private static boolean canApplyForDept(Actor actor, GwScope scope, long deptId) {
        if (scope.kind() == DataScope.ALL || scope.seesDepartment(deptId)) return true;
        return actor.deptId() != null && Long.toString(deptId).equals(actor.deptId());
    }

    private static Future<Long> activeOwnerDept(SqlClient conn, long userId, String field) {
        return first(conn, """
                SELECT dept_id FROM sys_user WHERE id=? AND enabled=1 AND deleted_at IS NULL FOR SHARE
                """, userId).map(row -> {
            if (row == null) throw ApiException.unprocessable(field, "VALIDATION_FAILED", "Owner must be an active user");
            return row.getLong("dept_id");
        });
    }

    private static Future<Void> validateProject(SqlClient conn, String projectCode, long deptId) {
        if (projectCode == null || projectCode.isEmpty()) return Future.succeededFuture();
        return first(conn, "SELECT dept_id, status FROM gw_project WHERE project_code=? FOR SHARE", projectCode)
                .map(row -> {
                    if (row == null) {
                        throw ApiException.unprocessable("payload/projectCode", "VALIDATION_FAILED",
                                "Project does not exist");
                    }
                    if (!"ACTIVE".equals(row.getString("status"))) {
                        throw ApiException.unprocessable("payload/projectCode", "VALIDATION_FAILED",
                                "Project is not ACTIVE");
                    }
                    if (row.getLong("dept_id") != deptId) {
                        throw ApiException.unprocessable("payload/projectCode", "VALIDATION_FAILED",
                                "Project does not belong to target department");
                    }
                    return null;
                });
    }

    private static Future<Void> lockModels(SqlClient conn, JsonArray models) {
        if (models == null || models.isEmpty()) return Future.succeededFuture();
        String marks = String.join(",", java.util.Collections.nCopies(models.size(), "?"));
        return sql(conn, "SELECT id FROM gw_model_route WHERE model_code IN (" + marks + ") ORDER BY model_code FOR SHARE",
                models.getList().toArray()).mapEmpty();
    }

    private static LocalDateTime parseExpiresAt(String expiresAt) {
        if (expiresAt == null) return null;
        LocalDateTime date = LocalDateTime.ofInstant(Instant.parse(expiresAt), ZoneOffset.UTC);
        if (date.getYear() < 1000 || date.getYear() > 9999) {
            throw ApiException.invalid("payload/expiresAt", "Timestamp is outside the supported range");
        }
        return date;
    }

    private Future<JsonObject> withApprovalLock(long approvalId, java.util.function.Supplier<Future<JsonObject>> action) {
        String lockKey = "gw:lock:approval:" + approvalId;
        String token = UUID.randomUUID().toString();
        return redis.send(Request.cmd(Command.SET).arg(scripts.key(lockKey)).arg(token).arg("NX").arg("PX").arg(LOCK_TTL_MS))
                .compose(acquired -> {
                    if (acquired == null) {
                        return Future.failedFuture(ApiException.conflict("Approval request is currently being processed"));
                    }
                    Future<JsonObject> run;
                    try {
                        run = action.get();
                    } catch (Throwable syncFailure) {
                        run = Future.failedFuture(syncFailure);
                    }
                    return run.transform(outcome -> releaseLock(lockKey, token).transform(ignored ->
                            outcome.succeeded()
                                    ? Future.succeededFuture(outcome.result())
                                    : Future.failedFuture(outcome.cause())));
                });
    }

    private Future<Void> releaseLock(String lockKey, String token) {
        return scripts.eval(GwScripts.UNLOCK, List.of(lockKey), token)
                .<Void>mapEmpty()
                .recover(ignored -> Future.succeededFuture());
    }

    private String nextRequestNo() {
        StringBuilder sb = new StringBuilder(21);
        sb.append("APR-").append(REQ_DATE.format(LocalDate.now(ZoneOffset.UTC))).append('-');
        for (int i = 0; i < 8; i++) {
            sb.append(CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)]);
        }
        return sb.toString();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) return value;
        return value.substring(0, maxLen);
    }

    private static JsonObject view(Row row) {
        Long targetKey = row.getLong("target_key_id");
        Long reviewer = row.getLong("reviewer_user_id");
        return timestamps(row, new JsonObject()
                .put("id", Long.toString(row.getLong("id")))
                .put("requestNo", row.getString("request_no"))
                .put("requestType", row.getString("request_type"))
                .put("deptId", Long.toString(row.getLong("dept_id")))
                .put("targetKeyId", targetKey == null ? null : Long.toString(targetKey))
                .put("payload", row.getJsonObject("payload_json"))
                .put("reason", row.getString("reason"))
                .put("status", row.getString("status"))
                .put("applicantUserId", Long.toString(row.getLong("applicant_user_id")))
                .put("reviewerUserId", reviewer == null ? null : Long.toString(reviewer))
                .put("reviewComment", row.getString("review_comment"))
                .put("reviewedAt", timestamp(row, "reviewed_at"))
                .put("executionResult", row.getJsonObject("execution_result_json")));
    }
}
