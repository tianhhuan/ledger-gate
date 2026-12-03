package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.ledger.core.error.LedgerException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import java.time.YearMonth;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwBudgets {
    private final Pool pool;
    private final GwEpochService epochs;
    private final GwLedgerBridge ledger;

    GwBudgets(Pool pool, GwEpochService epochs, GwLedgerBridge ledger) {
        this.pool = pool;
        this.epochs = epochs;
        this.ledger = ledger;
    }

    Future<JsonObject> list(RoutingContext ctx) {
        var page = page(ctx);
        YearMonth month = month();
        return GwScope.budgets(pool, actor(ctx)).compose(scope -> {
            var filter = new Filter().where("dept_id>0 AND dept_id IN (SELECT id FROM sys_dept)");
            scope.filterDepartments(filter, "dept_id");
            if (page.filter("deptId") instanceof String dept) filter.where("dept_id=?", id(dept, "deptId"));
            return filter.page(pool, page, "gw_dept_quota_policy", "dept_id", row -> view(row, row.getLong("dept_id"), month));
        });
    }

    Future<JsonObject> update(RoutingContext ctx) {
        long dept = id(ctx.pathParam("deptId"), "deptId");
        JsonObject body = body(ctx);
        long amount = amount(body, "monthlyBaseBudgetNanoUsd");
        long maxQuota = amount(body, "selfKeyMaxMonthlyQuotaNanoUsd");
        YearMonth month = month();
        return pool.withTransaction(conn -> GwScope.budgets(conn, actor(ctx)).compose(scope -> {
            if (!scope.seesDepartment(dept)) throw ApiException.forbidden();
            return requireRow(conn, "SELECT id FROM sys_dept WHERE id=? FOR SHARE", dept).compose(ignored ->
                    sql(conn, """
                            INSERT INTO gw_dept_quota_policy (dept_id,monthly_budget_nano_usd,warn_threshold_pct,
                                self_key_max_monthly_quota_nano_usd,self_key_max_rpm,self_key_max_tpm,
                                self_key_max_concurrent_jobs,enabled,updated_by,created_at,updated_at)
                            VALUES (?,?,?,?,?,?,?,1,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)) AS incoming
                            ON DUPLICATE KEY UPDATE monthly_budget_nano_usd=incoming.monthly_budget_nano_usd,
                                warn_threshold_pct=incoming.warn_threshold_pct,
                                self_key_max_monthly_quota_nano_usd=incoming.self_key_max_monthly_quota_nano_usd,
                                self_key_max_rpm=incoming.self_key_max_rpm,self_key_max_tpm=incoming.self_key_max_tpm,
                                self_key_max_concurrent_jobs=incoming.self_key_max_concurrent_jobs,
                                enabled=1,updated_by=incoming.updated_by,updated_at=incoming.updated_at
                            """, dept, amount, body.getInteger("warningThresholdPct"), maxQuota, body.getInteger("selfKeyMaxRpm"),
                            body.getInteger("selfKeyMaxTpm"), body.getInteger("selfKeyMaxConcurrentJobs"), scope.userId()));
        })).compose(ignored -> {
            Future<Void> grant = amount > 0 ? ledger.grantInitialDeptBudget(dept, month, amount) : Future.succeededFuture();
            // The policy has committed. Invalidate cached policy even if the independently posted grant fails.
            return grant.transform(outcome -> epochs.changed("budget:update").compose(epoch ->
                    outcome.succeeded() ? Future.succeededFuture() : Future.failedFuture(outcome.cause())));
        }).compose(ignored -> policy(dept)).compose(row -> view(row, dept, month));
    }

    Future<JsonObject> topUp(RoutingContext ctx) {
        long dept = id(ctx.pathParam("deptId"), "deptId");
        JsonObject body = body(ctx);
        long amount = amount(body, "amountNanoUsd");
        if (amount <= 0) throw ApiException.invalid("amountNanoUsd", "Top-up must be positive");
        String key = body.getString("idempotencyKey");
        if (key.isBlank()) throw ApiException.invalid("idempotencyKey", "Idempotency key is required");
        YearMonth month = month();
        return GwScope.budgets(pool, actor(ctx)).compose(scope -> {
            if (!scope.seesDepartment(dept)) throw ApiException.forbidden();
            return requireRow(pool, "SELECT id FROM sys_dept WHERE id=?", dept);
        }).compose(ignored -> ledger.topUpDeptBudget(dept, month, amount, key, body.getString("remark")))
                .compose(transaction -> epochs.changed("budget:top-up")
                        .compose(ignored -> policy(dept)).compose(row -> view(row, dept, month))
                        .map(budget -> new JsonObject().put("ledgerTransactionId", Long.toString(transaction)).put("budget", budget)));
    }

    Future<JsonObject> template(RoutingContext ctx) {
        String dept = actor(ctx).deptId();
        return GwKeyTemplates.effective(pool, dept == null ? null : id(dept, "deptId"), false)
                .map(template -> template.json().put("deptId", dept));
    }

    private Future<Row> policy(long dept) {
        return first(pool, "SELECT * FROM gw_dept_quota_policy WHERE dept_id=?", dept);
    }

    private Future<JsonObject> view(Row row, long dept, YearMonth month) {
        GwKeyTemplates template = row == null ? new GwKeyTemplates(0L, 0, 0, 0) : GwKeyTemplates.from(row);
        String base = row == null ? "0" : stringAmount(row, "monthly_budget_nano_usd");
        int warning = row == null ? 80 : row.getInteger("warn_threshold_pct");
        return ledger.getDeptMonthlySnapshot(dept, month).map(snapshot -> template.json()
                .put("deptId", Long.toString(dept)).put("budgetMonth", month.toString())
                .put("monthlyBaseBudgetNanoUsd", base).put("warningThresholdPct", warning)
                .put("ledgerAccountId", Long.toString(snapshot.ledgerAccountId())).put("budgetLimitNanoUsd", snapshot.budgetLimitNanoUsd())
                .put("spentNanoUsd", snapshot.spentNanoUsd()).put("frozenNanoUsd", snapshot.frozenNanoUsd())
                .put("availableNanoUsd", snapshot.availableNanoUsd()));
    }

    static Future<Object> mapFailure(Throwable failure) {
        if (!(failure instanceof LedgerException error)) return Future.failedFuture(failure);
        int status = switch (error.code()) {
            case LEDGER_INVALID_ARGUMENT, LEDGER_UNBALANCED_TX, LEDGER_ARITHMETIC_OVERFLOW -> 422;
            case LEDGER_ASSET_NOT_FOUND, LEDGER_ACCOUNT_NOT_FOUND, LEDGER_TX_NOT_FOUND, LEDGER_HOLD_NOT_FOUND -> 404;
            case LEDGER_INSUFFICIENT_BALANCE, LEDGER_IDEMPOTENCY_CONFLICT, LEDGER_ACCOUNT_NOT_ACTIVE,
                    LEDGER_ALREADY_REVERSED, LEDGER_HOLD_INVALID_STATE, LEDGER_ACCOUNT_CONFLICT -> 409;
        };
        return Future.failedFuture(new ApiException(status, error.code().name(), error.getMessage()));
    }
}
