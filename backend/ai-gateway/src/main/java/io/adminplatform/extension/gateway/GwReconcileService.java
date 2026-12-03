package io.adminplatform.extension.gateway;

import io.adminplatform.api.ApiException;
import io.adminplatform.api.PageQuery;
import io.ledger.core.LedgerFacade;
import io.ledger.core.model.ReconcileReport;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;
import io.vertx.mysqlclient.MySQLClient;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.adminplatform.extension.gateway.GwHttpSupport.*;

final class GwReconcileService {
    private static final Logger LOG = LoggerFactory.getLogger(GwReconcileService.class);
    private static final String LOCK_TTL_MS = "60000";
    private static final String UNLOCK_LUA =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";
    private static final int MAX_REPORT_MISMATCHES = 100;
    private static final int MAX_ERROR_LEN = 500;

    private final Vertx vertx;
    private final Pool pool;
    private final Redis redis;
    private final String redisPrefix;
    private final LedgerFacade ledger;
    private final GwAlertService alertService;
    private final long intervalMs;

    private long timerId = -1L;
    private volatile boolean stopped;
    private volatile LastRun lastRun = new LastRun(-1, 0);

    record LastRun(int status, long timestampSeconds) {}

    LastRun lastRun() { return lastRun; }

    GwReconcileService(Vertx vertx, Pool pool, Redis redis, String redisPrefix, LedgerFacade ledger,
                       GwAlertService alertService, long intervalMs) {
        this.vertx = vertx;
        this.pool = pool;
        this.redis = redis;
        this.redisPrefix = redisPrefix == null ? "" : redisPrefix;
        this.ledger = ledger;
        this.alertService = alertService;
        this.intervalMs = intervalMs;
    }

    void start() {
        stopped = false;
        if (intervalMs > 0) {
            timerId = vertx.setPeriodic(intervalMs, ignored -> runScheduled());
        }
    }

    void stop() {
        stopped = true;
        if (timerId != -1L) {
            vertx.cancelTimer(timerId);
            timerId = -1L;
        }
    }

    private void runScheduled() {
        if (stopped) return;
        executeRun("SCHEDULED", null, false).onFailure(failure -> {
            if (!stopped) LOG.warn("Scheduled ledger reconciliation failed", failure);
        });
    }

    Future<JsonObject> listRuns(RoutingContext ctx) {
        GwScope.requireAll(actor(ctx));
        Map<String, Object> params = ctx.get("parameters");
        long pageNum = ((Number) params.getOrDefault("page", 1)).longValue();
        int pageSize = ((Number) params.getOrDefault("size", 20)).intValue();
        PageQuery page = new PageQuery(pageNum, pageSize, null, null, params);
        String status = (String) params.get("status");
        String triggerType = (String) params.get("triggerType");

        var filter = new Filter();
        if (status != null) filter.where("status=?", status);
        if (triggerType != null) filter.where("trigger_type=?", triggerType);
        return filter.page(pool, page, "gw_reconcile_run", "started_at DESC, id DESC",
                row -> Future.succeededFuture(view(row)));
    }

    Future<JsonObject> triggerManual(RoutingContext ctx) {
        var actor = actor(ctx);
        GwScope.requireAll(actor);
        long actorId = id(actor.id(), "triggeredBy");
        return executeRun("MANUAL", actorId, true);
    }

    private Future<JsonObject> executeRun(String triggerType, Long triggeredBy, boolean manual) {
        if (stopped) return Future.succeededFuture(null);
        return withReconcileLock(manual, () -> {
            long startedNanos = System.nanoTime();
            // Step 2: Independent short INSERT for RUNNING record (connection released immediately).
            return pool.preparedQuery("""
                    INSERT INTO gw_reconcile_run
                      (ledger_code, trigger_type, triggered_by, status, balanced, started_at)
                    VALUES (?, ?, ?, 'RUNNING', 0, UTC_TIMESTAMP(3))
                    """).execute(Tuple.from(new Object[]{GwLedgerBridge.LEDGER, triggerType, triggeredBy}))
                    .compose(insert -> {
                        long runId = insert.property(MySQLClient.LAST_INSERTED_ID);
                        // Step 3: Call reconciliation with NO surrounding transaction.
                        return ledger.reconciliation().reconcile(GwLedgerBridge.LEDGER)
                                .transform(outcome -> {
                                    long durationMs = Math.max(0L, Math.min(Integer.MAX_VALUE,
                                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)));
                                    if (outcome.succeeded()) {
                                        ReconcileReport report = outcome.result();
                                        boolean balanced = report.balanced();
                                        String status = balanced ? "BALANCED" : "MISMATCH";
                                        int trialMismatches = (int) report.trialBalances().stream()
                                                .filter(tb -> !tb.balanced()).count();
                                        int balanceMismatches = report.balanceMismatches().size();
                                        int frozenMismatches = report.frozenMismatches().size();
                                        JsonObject reportJson = buildReportSummary(report);
                                        return updateAndFetchRun(runId, status, balanced,
                                                trialMismatches, balanceMismatches, frozenMismatches,
                                                reportJson, null, durationMs);
                                    }
                                    String errMsg = outcome.cause() == null || outcome.cause().getMessage() == null
                                            ? "Reconciliation failed"
                                            : outcome.cause().getMessage();
                                    return updateAndFetchRun(runId, "ERROR", false, 0, 0, 0,
                                            null, GwWebhookSender.truncate(errMsg, MAX_ERROR_LEN), durationMs);
                                });
                    }).onComplete(outcome -> {
                        int status = outcome.succeeded() && "BALANCED".equals(outcome.result().getString("status")) ? 1 : 0;
                        lastRun = new LastRun(status, Instant.now().getEpochSecond());
                    });
        }).compose(runView -> {
            if (runView == null || stopped) return Future.succeededFuture(runView);
            String status = runView.getString("status");
            if (("MISMATCH".equals(status) || "ERROR".equals(status)) && alertService != null) {
                return alertService.onReconcileAnomaly(runView)
                        .recover(failure -> {
                            LOG.warn("Failed to evaluate RECONCILE_MISMATCH alert rules after run {}",
                                    runView.getString("id"), failure);
                            return Future.succeededFuture();
                        })
                        .map(runView);
            }
            return Future.succeededFuture(runView);
        });
    }

    private Future<JsonObject> updateAndFetchRun(long runId, String status, boolean balanced,
                                                 int trialMismatches, int balanceMismatches, int frozenMismatches,
                                                 JsonObject reportJson, String errorMessage, long durationMs) {
        return pool.preparedQuery("""
                UPDATE gw_reconcile_run
                SET status=?, balanced=?, trial_mismatch_count=?, balance_mismatch_count=?, frozen_mismatch_count=?,
                    report_json=?, error_message=?, finished_at=UTC_TIMESTAMP(3), duration_ms=?
                WHERE id=?
                """).execute(Tuple.from(new Object[]{
                status, balanced ? 1 : 0, trialMismatches, balanceMismatches, frozenMismatches,
                reportJson, errorMessage, durationMs, runId
        })).compose(ignored -> requireRow(pool, "SELECT * FROM gw_reconcile_run WHERE id=?", runId))
                .map(GwReconcileService::view);
    }

    static JsonObject buildReportSummary(ReconcileReport report) {
        JsonArray trials = new JsonArray();
        for (ReconcileReport.TrialBalance tb : report.trialBalances()) {
            trials.add(new JsonObject()
                    .put("assetCode", tb.assetCode())
                    .put("debit", tb.debit().toString())
                    .put("credit", tb.credit().toString())
                    .put("balanced", tb.balanced()));
        }
        JsonArray balances = boundedMismatches(report.balanceMismatches());
        JsonArray frozen = boundedMismatches(report.frozenMismatches());
        return new JsonObject()
                .put("ledgerCode", report.ledgerCode())
                .put("balanced", report.balanced())
                .put("trialBalances", trials)
                .put("balanceMismatches", balances)
                .put("balanceMismatchTotal", report.balanceMismatches().size())
                .put("balanceMismatchesTruncated", report.balanceMismatches().size() > MAX_REPORT_MISMATCHES)
                .put("frozenMismatches", frozen)
                .put("frozenMismatchTotal", report.frozenMismatches().size())
                .put("frozenMismatchesTruncated", report.frozenMismatches().size() > MAX_REPORT_MISMATCHES);
    }

    private static JsonArray boundedMismatches(List<ReconcileReport.AccountMismatch> items) {
        JsonArray arr = new JsonArray();
        int limit = Math.min(items.size(), MAX_REPORT_MISMATCHES);
        for (int i = 0; i < limit; i++) {
            ReconcileReport.AccountMismatch m = items.get(i);
            arr.add(new JsonObject()
                    .put("accountId", Long.toString(m.accountId()))
                    .put("assetCode", m.assetCode())
                    .put("actual", Long.toString(m.actual()))
                    .put("expected", m.expected().toString()));
        }
        return arr;
    }

    private Future<JsonObject> withReconcileLock(boolean manual, Supplier<Future<JsonObject>> action) {
        String lockKey = redisPrefix + "gw:lock:reconcile:" + GwLedgerBridge.LEDGER;
        String token = UUID.randomUUID().toString();
        return redis.send(Request.cmd(Command.SET).arg(lockKey).arg(token).arg("NX").arg("PX").arg(LOCK_TTL_MS))
                .compose(acquired -> {
                    if (acquired == null) {
                        if (manual) {
                            return Future.failedFuture(ApiException.conflict("Reconciliation run is already in progress"));
                        }
                        return Future.succeededFuture(null);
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
        return redis.send(Request.cmd(Command.EVAL).arg(UNLOCK_LUA).arg(1).arg(lockKey).arg(token))
                .<Void>mapEmpty()
                .recover(ignored -> Future.succeededFuture());
    }

    private static JsonObject view(Row row) {
        Long triggeredBy = row.getLong("triggered_by");
        Object durVal = row.getValue("duration_ms");
        Integer durationMs = durVal instanceof Number n ? n.intValue() : null;
        return new JsonObject()
                .put("id", Long.toString(row.getLong("id")))
                .put("ledgerCode", row.getString("ledger_code"))
                .put("triggerType", row.getString("trigger_type"))
                .put("triggeredBy", triggeredBy == null ? null : Long.toString(triggeredBy))
                .put("status", row.getString("status"))
                .put("balanced", boolVal(row, "balanced"))
                .put("trialMismatchCount", numVal(row, "trial_mismatch_count"))
                .put("balanceMismatchCount", numVal(row, "balance_mismatch_count"))
                .put("frozenMismatchCount", numVal(row, "frozen_mismatch_count"))
                .put("report", row.getJsonObject("report_json"))
                .put("errorMessage", row.getString("error_message"))
                .put("startedAt", timestamp(row, "started_at"))
                .put("finishedAt", timestamp(row, "finished_at"))
                .put("durationMs", durationMs);
    }

    private static int numVal(Row row, String column) {
        Object val = row.getValue(column);
        return val instanceof Number n ? n.intValue() : 0;
    }

    private static boolean boolVal(Row row, String column) {
        Object val = row.getValue(column);
        if (val instanceof Boolean b) return b;
        return val instanceof Number n && n.intValue() != 0;
    }
}
