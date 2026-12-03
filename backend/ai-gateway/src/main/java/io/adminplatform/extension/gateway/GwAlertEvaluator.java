package io.adminplatform.extension.gateway;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

final class GwAlertEvaluator {
    private static final BigInteger HUNDRED = BigInteger.valueOf(100);
    private static final int MAX_TITLE_LEN = 200;

    private final Pool pool;
    private final GwLedgerBridge bridge;
    private final GwSpendCacheRehydrator rehydrator;
    private final Supplier<GwConfigSnapshot> snapshotSupplier;
    private final GwKeyCooldownTracker cooldowns;

    GwAlertEvaluator(Pool pool, GwLedgerBridge bridge, GwSpendCacheRehydrator rehydrator,
                     Supplier<GwConfigSnapshot> snapshotSupplier, GwKeyCooldownTracker cooldowns) {
        this.pool = pool;
        this.bridge = bridge;
        this.rehydrator = rehydrator;
        this.snapshotSupplier = snapshotSupplier;
        this.cooldowns = cooldowns;
    }

    record RuleSpec(long id, String name, String ruleType, String severity, Long deptId,
                    String projectCode, Long virtualKeyId, Long providerId,
                    Integer thresholdPercent, int minSampleCount, int cooldownSec,
                    String webhookUrl, String webhookSecret) {
        boolean hasWebhook() {
            return webhookUrl != null && !webhookUrl.isBlank();
        }
    }

    record AlertCandidate(Long deptId, String targetRef, String dedupKey, String title, JsonObject detail) {}

    Future<List<AlertCandidate>> evaluateRule(RuleSpec rule) {
        YearMonth month = YearMonth.now(ZoneOffset.UTC);
        return switch (rule.ruleType()) {
            case "DEPT_BUDGET_RATIO" -> evaluateDeptBudget(rule, month);
            case "PROJECT_BUDGET_RATIO" -> evaluateProjectBudget(rule, month);
            case "KEY_QUOTA_RATIO" -> evaluateKeyQuota(rule, month);
            case "PROVIDER_HEALTH" -> evaluateProviderHealth(rule);
            case "RECONCILE_MISMATCH" -> Future.succeededFuture(List.of());
            default -> Future.succeededFuture(List.of());
        };
    }

    AlertCandidate buildReconcileAnomalyCandidate(JsonObject runView) {
        String ledgerCode = runView.getString("ledgerCode", GwLedgerBridge.LEDGER);
        String status = runView.getString("status", "MISMATCH");
        String targetRef = "ledger:" + ledgerCode;
        String dedupKey = "RECONCILE_MISMATCH:" + ledgerCode + ":" + status;
        String title = truncate("Ledger reconciliation " + status + " for " + ledgerCode, MAX_TITLE_LEN);
        JsonObject detail = new JsonObject()
                .put("ruleType", "RECONCILE_MISMATCH")
                .put("runId", runView.getString("id"))
                .put("ledgerCode", ledgerCode)
                .put("triggerType", runView.getString("triggerType"))
                .put("status", status)
                .put("trialMismatchCount", runView.getInteger("trialMismatchCount", 0))
                .put("balanceMismatchCount", runView.getInteger("balanceMismatchCount", 0))
                .put("frozenMismatchCount", runView.getInteger("frozenMismatchCount", 0))
                .put("errorMessage", runView.getString("errorMessage"));
        return new AlertCandidate(null, targetRef, dedupKey, title, detail);
    }

    private Future<List<AlertCandidate>> evaluateDeptBudget(RuleSpec rule, YearMonth month) {
        if (rule.thresholdPercent() == null) return Future.succeededFuture(List.of());
        Future<List<Long>> deptIdsFuture;
        if (rule.deptId() != null) {
            deptIdsFuture = Future.succeededFuture(List.of(rule.deptId()));
        } else {
            deptIdsFuture = pool.preparedQuery("""
                    SELECT d.id FROM sys_dept d
                    WHERE d.enabled = 1
                      AND (EXISTS (SELECT 1 FROM gw_dept_quota_policy p WHERE p.dept_id = d.id AND p.enabled = 1)
                           OR EXISTS (SELECT 1 FROM gw_virtual_key k WHERE k.dept_id = d.id AND k.status = 'ACTIVE')
                           OR EXISTS (SELECT 1 FROM ledger_account a
                                      WHERE a.ledger_code = ? AND a.owner_type = 'DEPT' AND a.owner_id = CAST(d.id AS CHAR)))
                    ORDER BY d.id ASC
                    """).execute(Tuple.of(GwLedgerBridge.LEDGER)).map(rows -> {
                List<Long> ids = new ArrayList<>();
                for (Row row : rows) ids.add(row.getLong("id"));
                return ids;
            });
        }

        BigInteger threshold = BigInteger.valueOf(rule.thresholdPercent());
        String monthStr = month.toString();
        return deptIdsFuture.compose(deptIds -> {
            List<AlertCandidate> candidates = new ArrayList<>();
            Future<Void> chain = Future.succeededFuture();
            // Sequential execution keeps MYSQL_POOL_SIZE=1 safe.
            for (Long deptId : deptIds) {
                chain = chain.compose(ignored -> bridge.getDeptMonthlySnapshot(deptId, month).map(snapshot -> {
                    BigInteger limit = new BigInteger(snapshot.budgetLimitNanoUsd());
                    BigInteger spent = new BigInteger(snapshot.spentNanoUsd());
                    if (limit.signum() > 0 && ratioReached(spent, limit, threshold)) {
                        String targetRef = "dept:" + deptId;
                        String dedupKey = "DEPT_BUDGET_RATIO:" + deptId + ":" + monthStr + ":" + rule.thresholdPercent();
                        String title = truncate("Department #" + deptId + " budget usage reached "
                                + rule.thresholdPercent() + "%", MAX_TITLE_LEN);
                        JsonObject detail = new JsonObject()
                                .put("ruleType", "DEPT_BUDGET_RATIO")
                                .put("deptId", Long.toString(deptId))
                                .put("month", monthStr)
                                .put("budgetLimitNanoUsd", limit.toString())
                                .put("spentNanoUsd", spent.toString())
                                .put("frozenNanoUsd", snapshot.frozenNanoUsd())
                                .put("availableNanoUsd", snapshot.availableNanoUsd())
                                .put("thresholdPercent", rule.thresholdPercent());
                        candidates.add(new AlertCandidate(deptId, targetRef, dedupKey, title, detail));
                    }
                    return (Void) null;
                }));
            }
            return chain.map(candidates);
        });
    }

    private Future<List<AlertCandidate>> evaluateProjectBudget(RuleSpec rule, YearMonth month) {
        if (rule.thresholdPercent() == null) return Future.succeededFuture(List.of());
        StringBuilder projectSql = new StringBuilder(
                "SELECT project_code, name, dept_id, monthly_budget_nano_usd FROM gw_project WHERE status='ACTIVE' AND monthly_budget_nano_usd > 0");
        List<Object> projectArgs = new ArrayList<>();
        if (rule.projectCode() != null && !rule.projectCode().isEmpty()) {
            projectSql.append(" AND project_code = ?");
            projectArgs.add(rule.projectCode());
        } else if (rule.deptId() != null) {
            projectSql.append(" AND dept_id = ?");
            projectArgs.add(rule.deptId());
        }
        projectSql.append(" ORDER BY id ASC");

        return pool.preparedQuery(projectSql.toString()).execute(Tuple.from(projectArgs)).compose(projectRows -> {
            List<ProjectTarget> projects = new ArrayList<>();
            for (Row row : projectRows) {
                projects.add(new ProjectTarget(
                        row.getString("project_code"),
                        row.getString("name"),
                        row.getLong("dept_id"),
                        row.getLong("monthly_budget_nano_usd")));
            }
            if (projects.isEmpty()) return Future.succeededFuture(List.of());

            LocalDateTime start = month.atDay(1).atStartOfDay();
            LocalDateTime end = month.plusMonths(1).atDay(1).atStartOfDay();
            StringBuilder spendSql = new StringBuilder("""
                    SELECT project_code, CAST(COALESCE(SUM(billed_nano_usd), 0) AS CHAR) AS spent
                    FROM (
                      SELECT project_code, billed_nano_usd
                      FROM gw_usage_log
                      WHERE created_at >= ? AND created_at < ? AND project_code <> ''
                    """);
            List<Object> spendArgs = new ArrayList<>();
            spendArgs.add(start);
            spendArgs.add(end);
            if (rule.projectCode() != null && !rule.projectCode().isEmpty()) {
                spendSql.append(" AND project_code = ?");
                spendArgs.add(rule.projectCode());
            } else if (rule.deptId() != null) {
                spendSql.append(" AND dept_id = ?");
                spendArgs.add(rule.deptId());
            }
            spendSql.append("""
                      UNION ALL
                      SELECT project_code, billed_nano_usd
                      FROM gw_media_job
                      WHERE created_at >= ? AND created_at < ? AND billed_nano_usd > 0 AND project_code <> ''
                    """);
            spendArgs.add(start);
            spendArgs.add(end);
            if (rule.projectCode() != null && !rule.projectCode().isEmpty()) {
                spendSql.append(" AND project_code = ?");
                spendArgs.add(rule.projectCode());
            } else if (rule.deptId() != null) {
                spendSql.append(" AND dept_id = ?");
                spendArgs.add(rule.deptId());
            }
            spendSql.append(") t GROUP BY project_code");

            return pool.preparedQuery(spendSql.toString()).execute(Tuple.from(spendArgs)).map(spendRows -> {
                Map<String, BigInteger> spentByCode = new HashMap<>();
                for (Row row : spendRows) {
                    spentByCode.put(row.getString("project_code"), new BigInteger(row.getString("spent")));
                }
                BigInteger threshold = BigInteger.valueOf(rule.thresholdPercent());
                String monthStr = month.toString();
                List<AlertCandidate> candidates = new ArrayList<>();
                for (ProjectTarget p : projects) {
                    BigInteger budget = BigInteger.valueOf(p.monthlyBudgetNanoUsd());
                    BigInteger spent = spentByCode.getOrDefault(p.projectCode(), BigInteger.ZERO);
                    if (budget.signum() > 0 && ratioReached(spent, budget, threshold)) {
                        String targetRef = "project:" + p.projectCode();
                        String dedupKey = "PROJECT_BUDGET_RATIO:" + p.projectCode() + ":" + monthStr + ":" + rule.thresholdPercent();
                        String title = truncate("Project " + p.projectCode() + " budget usage reached "
                                + rule.thresholdPercent() + "%", MAX_TITLE_LEN);
                        JsonObject detail = new JsonObject()
                                .put("ruleType", "PROJECT_BUDGET_RATIO")
                                .put("deptId", Long.toString(p.deptId()))
                                .put("projectCode", p.projectCode())
                                .put("projectName", p.name())
                                .put("month", monthStr)
                                .put("monthlyBudgetNanoUsd", budget.toString())
                                .put("spentNanoUsd", spent.toString())
                                .put("thresholdPercent", rule.thresholdPercent());
                        candidates.add(new AlertCandidate(p.deptId(), targetRef, dedupKey, title, detail));
                    }
                }
                return candidates;
            });
        });
    }

    private Future<List<AlertCandidate>> evaluateKeyQuota(RuleSpec rule, YearMonth month) {
        if (rule.thresholdPercent() == null) return Future.succeededFuture(List.of());
        StringBuilder keySql = new StringBuilder("""
                SELECT id, name, dept_id, monthly_quota_nano_usd, total_quota_nano_usd
                FROM gw_virtual_key
                WHERE status = 'ACTIVE'
                  AND (expires_at IS NULL OR expires_at > UTC_TIMESTAMP(3))
                  AND (COALESCE(monthly_quota_nano_usd, 0) > 0 OR COALESCE(total_quota_nano_usd, 0) > 0)
                """);
        List<Object> keyArgs = new ArrayList<>();
        if (rule.virtualKeyId() != null) {
            keySql.append(" AND id = ?");
            keyArgs.add(rule.virtualKeyId());
        } else if (rule.deptId() != null) {
            keySql.append(" AND dept_id = ?");
            keyArgs.add(rule.deptId());
        }
        keySql.append(" ORDER BY id ASC");

        return pool.preparedQuery(keySql.toString()).execute(Tuple.from(keyArgs)).compose(keyRows -> {
            List<KeyTarget> targets = new ArrayList<>();
            for (Row row : keyRows) {
                targets.add(new KeyTarget(
                        row.getLong("id"),
                        row.getString("name"),
                        row.getLong("dept_id"),
                        row.getLong("monthly_quota_nano_usd"),
                        row.getLong("total_quota_nano_usd")));
            }
            if (targets.isEmpty()) return Future.succeededFuture(List.of());

            BigInteger threshold = BigInteger.valueOf(rule.thresholdPercent());
            String monthStr = month.toString();
            List<AlertCandidate> candidates = new ArrayList<>();
            Future<Void> chain = Future.succeededFuture();
            // Sequential calls keep MYSQL_POOL_SIZE=1 safe when rehydrator misses Redis.
            for (KeyTarget key : targets) {
                chain = chain.compose(ignored -> rehydrator.ensureKeySpend(key.id(), month).map(spend -> {
                    BigInteger monthSpent = new BigInteger(spend.currentMonthUsedNanoUsd());
                    BigInteger totalSpent = new BigInteger(spend.totalUsedNanoUsd());
                    boolean monthHit = key.monthlyQuotaNanoUsd() != null && key.monthlyQuotaNanoUsd() > 0
                            && ratioReached(monthSpent, BigInteger.valueOf(key.monthlyQuotaNanoUsd()), threshold);
                    boolean totalHit = key.totalQuotaNanoUsd() != null && key.totalQuotaNanoUsd() > 0
                            && ratioReached(totalSpent, BigInteger.valueOf(key.totalQuotaNanoUsd()), threshold);
                    if (monthHit || totalHit) {
                        String targetRef = "key:" + key.id();
                        String bucket = monthHit ? monthStr : "total";
                        String dedupKey = "KEY_QUOTA_RATIO:" + key.id() + ":" + bucket + ":" + rule.thresholdPercent();
                        String title = truncate("Virtual key #" + key.id() + " quota usage reached "
                                + rule.thresholdPercent() + "%", MAX_TITLE_LEN);
                        JsonObject detail = new JsonObject()
                                .put("ruleType", "KEY_QUOTA_RATIO")
                                .put("deptId", Long.toString(key.deptId()))
                                .put("virtualKeyId", Long.toString(key.id()))
                                .put("keyName", key.name())
                                .put("month", monthStr)
                                .put("monthlyQuotaNanoUsd", key.monthlyQuotaNanoUsd() == null ? null : Long.toString(key.monthlyQuotaNanoUsd()))
                                .put("monthSpentNanoUsd", monthSpent.toString())
                                .put("totalQuotaNanoUsd", key.totalQuotaNanoUsd() == null ? null : Long.toString(key.totalQuotaNanoUsd()))
                                .put("totalSpentNanoUsd", totalSpent.toString())
                                .put("monthlyTriggered", monthHit)
                                .put("totalTriggered", totalHit)
                                .put("thresholdPercent", rule.thresholdPercent());
                        candidates.add(new AlertCandidate(key.deptId(), targetRef, dedupKey, title, detail));
                    }
                    return (Void) null;
                }));
            }
            return chain.map(candidates);
        });
    }

    private Future<List<AlertCandidate>> evaluateProviderHealth(RuleSpec rule) {
        if (rule.thresholdPercent() == null) return Future.succeededFuture(List.of());
        StringBuilder providerSql = new StringBuilder("SELECT id, name FROM gw_provider WHERE enabled = 1");
        List<Object> providerArgs = new ArrayList<>();
        if (rule.providerId() != null) {
            providerSql.append(" AND id = ?");
            providerArgs.add(rule.providerId());
        }
        providerSql.append(" ORDER BY id ASC");

        return pool.preparedQuery(providerSql.toString()).execute(Tuple.from(providerArgs)).compose(providerRows -> {
            List<ProviderTarget> providers = new ArrayList<>();
            for (Row row : providerRows) {
                providers.add(new ProviderTarget(row.getLong("id"), row.getString("name")));
            }
            if (providers.isEmpty()) return Future.succeededFuture(List.of());

            LocalDateTime oneHourAgo = LocalDateTime.ofInstant(Instant.now().minus(1, ChronoUnit.HOURS), ZoneOffset.UTC);
            StringBuilder usageSql = new StringBuilder("""
                    SELECT provider_id,
                           COUNT(*) AS total_count,
                           COALESCE(SUM(CASE WHEN status_code >= 400 OR (error_code IS NOT NULL AND error_code <> '')
                                             THEN 1 ELSE 0 END), 0) AS fail_count
                    FROM gw_usage_log
                    WHERE provider_id IS NOT NULL AND created_at >= ?
                    """);
            List<Object> usageArgs = new ArrayList<>();
            usageArgs.add(oneHourAgo);
            if (rule.providerId() != null) {
                usageSql.append(" AND provider_id = ?");
                usageArgs.add(rule.providerId());
            }
            usageSql.append(" GROUP BY provider_id");

            return pool.preparedQuery(usageSql.toString()).execute(Tuple.from(usageArgs)).map(usageRows -> {
                Map<Long, UsageHealthStats> statsByProvider = new HashMap<>();
                for (Row row : usageRows) {
                    long pid = row.getLong("provider_id");
                    long total = ((Number) row.getValue("total_count")).longValue();
                    long failed = ((Number) row.getValue("fail_count")).longValue();
                    statsByProvider.put(pid, new UsageHealthStats(total, failed));
                }

                GwConfigSnapshot snapshot = snapshotSupplier.get();
                Map<Long, GwConfigSnapshot.Provider> snapProviders = snapshot == null ? Map.of() : snapshot.providers();
                BigInteger threshold = BigInteger.valueOf(rule.thresholdPercent());
                List<AlertCandidate> candidates = new ArrayList<>();

                for (ProviderTarget p : providers) {
                    GwConfigSnapshot.Provider snapProvider = snapProviders.get(p.id());
                    int totalKeys = snapProvider == null ? 0 : snapProvider.keys().size();
                    int coolingKeys = 0;
                    if (snapProvider != null && totalKeys > 0) {
                        for (GwConfigSnapshot.ProviderKey pk : snapProvider.keys()) {
                            if (cooldowns.isCoolingDown(pk.id())) {
                                coolingKeys++;
                            }
                        }
                    }
                    boolean allKeysCoolingDown = totalKeys > 0 && coolingKeys == totalKeys;

                    UsageHealthStats stats = statsByProvider.getOrDefault(p.id(), new UsageHealthStats(0L, 0L));
                    boolean errorRateTriggered = stats.total() >= rule.minSampleCount()
                            && ratioReached(BigInteger.valueOf(stats.failed()), BigInteger.valueOf(stats.total()), threshold);

                    if (allKeysCoolingDown || errorRateTriggered) {
                        String targetRef = "provider:" + p.id();
                        String dedupKey = "PROVIDER_HEALTH:" + p.id();
                        String title = truncate("Provider " + p.name() + " health degraded", MAX_TITLE_LEN);
                        JsonObject detail = new JsonObject()
                                .put("ruleType", "PROVIDER_HEALTH")
                                .put("providerId", Long.toString(p.id()))
                                .put("providerName", p.name())
                                .put("allKeysCoolingDown", allKeysCoolingDown)
                                .put("totalKeys", totalKeys)
                                .put("coolingDownKeys", coolingKeys)
                                .put("windowRequests", stats.total())
                                .put("windowFailures", stats.failed())
                                .put("minSampleCount", rule.minSampleCount())
                                .put("thresholdPercent", rule.thresholdPercent())
                                .put("errorRateTriggered", errorRateTriggered);
                        candidates.add(new AlertCandidate(null, targetRef, dedupKey, title, detail));
                    }
                }
                return candidates;
            });
        });
    }

    static boolean ratioReached(BigInteger numerator, BigInteger denominator, BigInteger thresholdPercent) {
        if (denominator.signum() <= 0) return false;
        return numerator.multiply(HUNDRED).compareTo(denominator.multiply(thresholdPercent)) >= 0;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) return value;
        return value.substring(0, maxLen);
    }

    private record ProjectTarget(String projectCode, String name, long deptId, long monthlyBudgetNanoUsd) {}

    private record KeyTarget(long id, String name, long deptId, Long monthlyQuotaNanoUsd, Long totalQuotaNanoUsd) {}

    private record ProviderTarget(long id, String name) {}

    private record UsageHealthStats(long total, long failed) {}
}
