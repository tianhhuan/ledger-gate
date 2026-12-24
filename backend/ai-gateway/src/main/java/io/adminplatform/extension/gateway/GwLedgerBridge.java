package io.adminplatform.extension.gateway;

import io.ledger.core.LedgerFacade;
import io.ledger.core.command.CreateAccountCommand;
import io.ledger.core.command.CreateHoldCommand;
import io.ledger.core.command.EntryCommand;
import io.ledger.core.command.PostTxCommand;
import io.ledger.core.command.SettleHoldCommand;
import io.ledger.core.command.VoidHoldCommand;
import io.ledger.core.error.LedgerErrorCode;
import io.ledger.core.error.LedgerException;
import io.ledger.core.model.Account;
import io.ledger.core.model.Hold;
import io.ledger.core.model.HoldStatus;
import io.ledger.core.model.Page;
import io.ledger.core.model.Posting;
import io.ledger.core.model.StatementEntry;
import io.ledger.core.model.AccountType;
import io.ledger.core.model.Direction;
import io.ledger.core.model.OverdraftPolicy;
import io.ledger.core.model.TxType;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import java.math.BigInteger;
import java.time.Instant;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static io.ledger.core.error.LedgerErrorCode.LEDGER_IDEMPOTENCY_CONFLICT;

public final class GwLedgerBridge {
    private static final Logger LOG = LoggerFactory.getLogger(GwLedgerBridge.class);
    public static final String LEDGER = "AI_GATEWAY";
    public static final String ASSET = "USD_NANO";
    private static final DateTimeFormatter CYCLE = DateTimeFormatter.ofPattern("yyyyMM");
    private final LedgerFacade ledger;
    private Future<Void> initialization;

    public GwLedgerBridge(LedgerFacade ledger) { this.ledger = ledger; }

    public Future<Void> initialize() {
        return ledger.assets().registerAsset(new io.ledger.core.command.RegisterAssetCommand(ASSET, "美元", 9, "$"))
                .compose(asset -> account("SYS:BUDGET_ISSUANCE", "预算发行", AccountType.EXPENSE, Direction.DEBIT, null, null, OverdraftPolicy.ALLOW))
                .compose(a -> account("SYS:INTERNAL_REVENUE", "内部收入", AccountType.REVENUE, Direction.CREDIT, null, null, OverdraftPolicy.ALLOW))
                .compose(a -> account("SYS:UPSTREAM_COGS", "上游成本", AccountType.EXPENSE, Direction.DEBIT, null, null, OverdraftPolicy.ALLOW))
                .mapEmpty();
    }

    private synchronized Future<Void> ready() {
        if (initialization == null || initialization.failed()) initialization = initialize();
        return initialization;
    }

    public Future<Account> vendorPayable(long providerId) {
        return account("SYS:VENDOR_PAYABLE:" + providerId, "供应商应付 " + providerId,
                AccountType.LIABILITY, Direction.CREDIT, null, null, OverdraftPolicy.ALLOW);
    }

    public Future<Account> deptBudget(long deptId, YearMonth month) {
        return account(accountCode(deptId, month), "部门 " + deptId + " 网关预算 " + month,
                AccountType.LIABILITY, Direction.CREDIT, "DEPT", Long.toString(deptId), OverdraftPolicy.SOFT_LIMIT);
    }

    public Future<Void> grantDept(long deptId, YearMonth month, long amount, String idempotencyKey) {
        if (amount < 0) return Future.failedFuture(new IllegalArgumentException("Grant must be non-negative"));
        if (amount == 0) return ready().compose(ignored -> deptBudget(deptId, month)).mapEmpty();
        return postGrant(deptId, month, amount, idempotencyKey, "AI gateway department budget grant").mapEmpty();
    }

    private Future<Posting> postGrant(long deptId, YearMonth month, long amount, String key, String memo) {
        return ready().compose(ignored -> Future.all(deptBudget(deptId, month),
                account("SYS:BUDGET_ISSUANCE", "预算发行", AccountType.EXPENSE, Direction.DEBIT, null, null, OverdraftPolicy.ALLOW)))
                .compose(accounts -> {
                    Account budget = accounts.resultAt(0);
                    Account issuance = accounts.resultAt(1);
                    return ledger.posting().postTransaction(new PostTxCommand(LEDGER, key, TxType.GRANT,
                            List.of(new EntryCommand(issuance.id(), ASSET, Direction.DEBIT, amount),
                                    new EntryCommand(budget.id(), ASSET, Direction.CREDIT, amount)),
                            "GW_DEPT_BUDGET", Long.toString(deptId), memo, new JsonObject(), "system"));
                });
    }

    Future<Void> grantInitialDeptBudget(long deptId, YearMonth month, long amount) {
        return grantDept(deptId, month, amount, "gw:initial:" + deptId + ":" + month.format(CYCLE))
                .recover(failure -> {
                    // The first successful positive policy write fixes the grant for this month.
                    if (failure instanceof LedgerException error && error.code() == LEDGER_IDEMPOTENCY_CONFLICT)
                        return Future.succeededFuture();
                    return Future.failedFuture(failure);
                });
    }

    public Future<Void> topUpDeptBudget(long deptId, YearMonth month, long amount, String idempotencyKey) {
        return grantDept(deptId, month, amount, idempotencyKey);
    }

    Future<Long> topUpDeptBudget(long deptId, YearMonth month, long amount, String idempotencyKey, String remark) {
        if (amount < 1) return Future.failedFuture(new IllegalArgumentException("Top-up must be positive"));
        String key = "gw:top-up:" + deptId + ":" + month.format(CYCLE) + ":" + VirtualKeyCodec.sha256(idempotencyKey);
        return postGrant(deptId, month, amount, key, remark).map(posting -> posting.transaction().id());
    }

    public Future<MonthlySnapshot> getDeptMonthlySnapshot(long deptId, YearMonth month) {
        return ready().compose(ignored -> deptBudget(deptId, month)).compose(account -> monthlySnapshot(account.id(), 2));
    }

    public Future<Map<Long, String>> getDeptMonthlyLimits(Pool pool, List<Long> deptIds, YearMonth month) {
        if (deptIds.isEmpty()) return Future.succeededFuture(Map.of());
        var codeToDept = new java.util.HashMap<String, Long>(deptIds.size());
        var params = new ArrayList<Object>(deptIds.size() + 1);
        params.add(LEDGER);
        for (Long deptId : deptIds) {
            String code = accountCode(deptId, month);
            codeToDept.put(code, deptId);
            params.add(code);
        }
        String marks = String.join(",", java.util.Collections.nCopies(deptIds.size(), "?"));
        String sql = """
                SELECT a.account_code,
                       CAST(COALESCE(SUM(CASE
                           WHEN t.tx_type = 'GRANT' THEN CASE WHEN e.direction = 'CREDIT' THEN e.amount ELSE -e.amount END
                           WHEN t.tx_type = 'REVERSAL' AND orig.tx_type = 'GRANT' THEN CASE WHEN e.direction = 'CREDIT' THEN e.amount ELSE -e.amount END
                           ELSE 0
                       END), 0) AS CHAR) AS limit_sum
                FROM ledger_account a
                LEFT JOIN ledger_entry e ON e.account_id = a.id AND e.ledger_code = a.ledger_code
                LEFT JOIN ledger_tx t ON t.id = e.tx_id AND t.tx_type IN ('GRANT', 'REVERSAL')
                LEFT JOIN ledger_tx orig ON orig.id = t.reversal_of_tx_id
                WHERE a.ledger_code = ? AND a.account_code IN (""" + marks + ") GROUP BY a.account_code";
        return pool.preparedQuery(sql).execute(Tuple.from(params)).map(rows -> {
            var limits = new java.util.HashMap<Long, String>(deptIds.size());
            for (Long deptId : deptIds) limits.put(deptId, "0");
            for (Row row : rows) {
                Long deptId = codeToDept.get(row.getString("account_code"));
                if (deptId != null) limits.put(deptId, row.getString("limit_sum"));
            }
            return Map.copyOf(limits);
        });
    }

    private Future<MonthlySnapshot> monthlySnapshot(long accountId, int retries) {
        return ledger.accounts().listAccountEntries(LEDGER, accountId, 1, 100).compose(first ->
                sumGrants(accountId, first, first.total(), BigInteger.ZERO).compose(limit ->
                        ledger.accounts().getAccount(LEDGER, accountId).compose(account ->
                                ledger.accounts().listAccountEntries(LEDGER, accountId, 1, 1).compose(latest -> {
                                    // Entries are append-only. Check that the scan and account read saw the same history.
                                    if (first.total() != latest.total()) {
                                        if (retries > 0) return monthlySnapshot(accountId, retries - 1);
                                        return Future.failedFuture("Department budget changed during the snapshot");
                                    }
                                    return Future.succeededFuture(monthlyAmounts(account.id(), account.balance(), account.frozen(), limit));
                                }))));
    }

    static MonthlySnapshot monthlyAmounts(long accountId, long balance, long frozenAmount, BigInteger limit) {
        BigInteger currentBalance = BigInteger.valueOf(balance);
        BigInteger frozen = BigInteger.valueOf(frozenAmount);
        return new MonthlySnapshot(accountId, limit.toString(), limit.subtract(currentBalance).toString(),
                frozen.toString(), currentBalance.subtract(frozen).toString());
    }

    private Future<BigInteger> sumGrants(long accountId, Page<StatementEntry> page, long total, BigInteger running) {
        var grants = page.items().stream().map(item -> {
            if (item.txType() == TxType.GRANT) return Future.succeededFuture(signedAmount(item));
            if (item.txType() != TxType.REVERSAL) return Future.succeededFuture(BigInteger.ZERO);
            return ledger.posting().getTransaction(LEDGER, item.entry().txId()).compose(reversal ->
                    ledger.posting().getTransaction(LEDGER, reversal.transaction().reversalOfTxId()))
                    .map(original -> original.transaction().txType() == TxType.GRANT ? signedAmount(item) : BigInteger.ZERO);
        }).toList();
        return Future.all(grants).compose(ignored -> {
            BigInteger sum = grants.stream().map(Future::result).reduce(running, BigInteger::add);
            if ((long) page.page() * page.pageSize() >= total) return Future.succeededFuture(sum);
            return ledger.accounts().listAccountEntries(LEDGER, accountId, page.page() + 1, page.pageSize())
                    .compose(next -> sumGrants(accountId, next, total, sum));
        });
    }

    private static BigInteger signedAmount(StatementEntry item) {
        BigInteger amount = BigInteger.valueOf(item.entry().amount());
        return item.entry().direction() == Direction.CREDIT ? amount : amount.negate();
    }

    public record MonthlySnapshot(long ledgerAccountId, String budgetLimitNanoUsd, String spentNanoUsd,
                                  String frozenNanoUsd, String availableNanoUsd) {}

    public Future<Snapshot> getDeptMonthlySnapshot(long deptId, YearMonth month, long budgetLimitNanoUsd) {
        if (budgetLimitNanoUsd < 0) return Future.failedFuture(new IllegalArgumentException("Budget must be non-negative"));
        return deptBudget(deptId, month).map(account -> {
            BigInteger spent = BigInteger.valueOf(account.balance()).negate();
            BigInteger frozen = BigInteger.valueOf(account.frozen());
            BigInteger available = BigInteger.valueOf(budgetLimitNanoUsd).subtract(spent).subtract(frozen);
            return new Snapshot(account.id(), budgetLimitNanoUsd, spent.toString(), frozen.toString(), available.toString());
        });
    }

    private Future<Account> account(String code, String name, AccountType type, Direction side,
                                    String ownerType, String ownerId, OverdraftPolicy overdraft) {
        return ledger.accounts().createOrGetAccount(new CreateAccountCommand(LEDGER, code, name, ASSET,
                type, side, ownerType, ownerId, overdraft, new JsonObject()));
    }

    public Future<Void> postUsageBatch(Pool pool, YearMonth cycle, long deptId, List<UsageRecordEvent> items) {
        List<UsageRecordEvent> billable = new ArrayList<>();
        BigInteger totalBilled = BigInteger.ZERO;
        BigInteger totalCost = BigInteger.ZERO;
        Map<Long, BigInteger> providerCosts = new TreeMap<>();
        for (UsageRecordEvent item : items) {
            BigInteger billed = item.billedNanoUsd() == null ? BigInteger.ZERO : item.billedNanoUsd().max(BigInteger.ZERO);
            BigInteger cost = item.upstreamCostNanoUsd() == null ? BigInteger.ZERO : item.upstreamCostNanoUsd().max(BigInteger.ZERO);
            if (billed.signum() == 0 && cost.signum() == 0) continue;
            billable.add(item);
            totalBilled = totalBilled.add(billed);
            totalCost = totalCost.add(cost);
            if (cost.signum() > 0 && item.providerId() != null) {
                providerCosts.merge(item.providerId(), cost, BigInteger::add);
            }
        }
        if (billable.isEmpty() || (totalBilled.signum() == 0 && providerCosts.isEmpty())) {
            return Future.succeededFuture();
        }
        long billedLong = exactAmount(totalBilled);
        long costLong = exactAmount(totalCost);
        Map<Long, Long> providerLongs = new TreeMap<>();
        providerCosts.forEach((pid, val) -> {
            long amount = exactAmount(val);
            if (amount > 0) providerLongs.put(pid, amount);
        });
        String billingCycle = cycle.toString();
        String batchKey = "gw:usage-batch:" + cycle.format(CYCLE) + ":" + deptId + ":" + UUID.randomUUID();
        List<String> requestIds = billable.stream().map(UsageRecordEvent::requestId).toList();

        return postBatchEntries(batchKey, cycle, deptId, billable.size(), billedLong, providerLongs)
                .compose(txId -> recordBatchAndLinkLogs(pool, batchKey, billingCycle, deptId, billable.size(),
                        billedLong, costLong, txId, "POSTED", requestIds))
                .recover(failure -> {
                    LOG.error("Failed to post gateway usage batch {} for dept {} cycle {}", batchKey, deptId, billingCycle, failure);
                    return recordBatchAndLinkLogs(pool, batchKey, billingCycle, deptId, billable.size(),
                            billedLong, costLong, null, "FAILED", requestIds);
                });
    }

    public Future<Integer> retryFailedLedgerBatches(Pool pool) {
        return pool.preparedQuery(
                "SELECT id, batch_key, billing_cycle, dept_id, item_count, billed_nano_usd FROM gw_ledger_batch WHERE status='FAILED' ORDER BY id ASC")
                .execute().compose(rows -> {
                    Future<Integer> chain = Future.succeededFuture(0);
                    for (Row row : rows) {
                        long batchId = row.getLong("id");
                        String batchKey = row.getString("batch_key");
                        YearMonth cycle = YearMonth.parse(row.getString("billing_cycle"));
                        long deptId = row.getLong("dept_id");
                        int itemCount = row.getInteger("item_count");
                        long billed = row.getLong("billed_nano_usd");
                        chain = chain.compose(succeeded -> pool.preparedQuery(
                                "SELECT provider_id, SUM(upstream_cost_nano_usd) AS cost FROM gw_usage_log WHERE ledger_batch_id=? GROUP BY provider_id")
                                .execute(Tuple.of(batchId)).compose(costRows -> {
                                    Map<Long, Long> providerCosts = new TreeMap<>();
                                    for (Row costRow : costRows) {
                                        Long providerId = costRow.getLong("provider_id");
                                        Number costVal = (Number) costRow.getValue("cost");
                                        long cost = costVal == null ? 0L : costVal.longValue();
                                        if (providerId != null && cost > 0) providerCosts.put(providerId, cost);
                                    }
                                    return postBatchEntries(batchKey, cycle, deptId, itemCount, billed, providerCosts)
                                            .compose(txId -> pool.preparedQuery(
                                                    "UPDATE gw_ledger_batch SET status='POSTED', ledger_tx_id=? WHERE id=?")
                                                    .execute(Tuple.of(txId, batchId)).map(succeeded + 1));
                                }).recover(failure -> {
                                    LOG.error("Retry failed for ledger batch {}", batchKey, failure);
                                    return Future.succeededFuture(succeeded);
                                }));
                    }
                    return chain;
                });
    }

    private Future<Long> postBatchEntries(String batchKey, YearMonth cycle, long deptId, int itemCount,
                                          long totalBilled, Map<Long, Long> providerCosts) {
        return ready().compose(ignored -> {
            List<Future<Account>> accountFutures = new ArrayList<>();
            accountFutures.add(deptBudget(deptId, cycle));
            accountFutures.add(account("SYS:INTERNAL_REVENUE", "内部收入", AccountType.REVENUE, Direction.CREDIT, null, null, OverdraftPolicy.ALLOW));
            accountFutures.add(account("SYS:UPSTREAM_COGS", "上游成本", AccountType.EXPENSE, Direction.DEBIT, null, null, OverdraftPolicy.ALLOW));
            List<Long> providerIds = new ArrayList<>(providerCosts.keySet());
            for (Long providerId : providerIds) {
                accountFutures.add(vendorPayable(providerId));
            }
            return Future.all(accountFutures).compose(all -> {
                Account deptAccount = all.resultAt(0);
                Account revenueAccount = all.resultAt(1);
                Account cogsAccount = all.resultAt(2);
                List<EntryCommand> entries = new ArrayList<>();
                if (totalBilled > 0) {
                    entries.add(new EntryCommand(deptAccount.id(), ASSET, Direction.DEBIT, totalBilled));
                    entries.add(new EntryCommand(revenueAccount.id(), ASSET, Direction.CREDIT, totalBilled));
                }
                for (int i = 0; i < providerIds.size(); i++) {
                    long cost = providerCosts.get(providerIds.get(i));
                    if (cost > 0) {
                        Account vendor = all.resultAt(3 + i);
                        entries.add(new EntryCommand(cogsAccount.id(), ASSET, Direction.DEBIT, cost));
                        entries.add(new EntryCommand(vendor.id(), ASSET, Direction.CREDIT, cost));
                    }
                }
                if (entries.isEmpty()) return Future.failedFuture(new IllegalStateException("Empty ledger batch entries"));
                return ledger.posting().postTransaction(new PostTxCommand(LEDGER, batchKey, TxType.CONSUME, entries,
                        "GW_USAGE_BATCH", Long.toString(deptId), "AI gateway usage batch " + cycle,
                        new JsonObject().put("billingCycle", cycle.toString()).put("deptId", deptId).put("itemCount", itemCount),
                        "system")).map(posting -> posting.transaction().id());
            });
        });
    }

    private Future<Void> recordBatchAndLinkLogs(Pool pool, String batchKey, String billingCycle, long deptId,
                                                int itemCount, long billedNanoUsd, long upstreamCostNanoUsd,
                                                Long ledgerTxId, String status, List<String> requestIds) {
        return pool.preparedQuery("""
                INSERT INTO gw_ledger_batch
                (batch_key,billing_cycle,dept_id,item_count,billed_nano_usd,upstream_cost_nano_usd,ledger_tx_id,status,created_at)
                VALUES (?,?,?,?,?,?,?,?,UTC_TIMESTAMP(3))
                ON DUPLICATE KEY UPDATE ledger_tx_id=VALUES(ledger_tx_id), status=VALUES(status)
                """).execute(Tuple.from(new Object[]{batchKey, billingCycle, deptId, itemCount,
                        billedNanoUsd, upstreamCostNanoUsd, ledgerTxId, status}))
                .compose(ignored -> pool.preparedQuery("SELECT id FROM gw_ledger_batch WHERE batch_key=?").execute(Tuple.of(batchKey)))
                .compose(rows -> {
                    long batchId = rows.iterator().next().getLong("id");
                    if (requestIds.isEmpty()) return Future.succeededFuture();
                    String marks = String.join(",", java.util.Collections.nCopies(requestIds.size(), "?"));
                    List<Object> params = new ArrayList<>(1 + requestIds.size());
                    params.add(batchId);
                    params.addAll(requestIds);
                    return pool.preparedQuery("UPDATE gw_usage_log SET ledger_batch_id=? WHERE request_id IN (" + marks + ")")
                            .execute(Tuple.from(params)).mapEmpty();
                });
    }

    public Future<Long> createMediaHold(long deptId, YearMonth month, String jobId,
                                        long estimatedCostNanoUsd, Instant expiresAt) {
        if (estimatedCostNanoUsd <= 0) {
            return ready().compose(ignored -> deptBudget(deptId, month)).map((Long) null);
        }
        Instant expiry = expiresAt != null ? expiresAt : Instant.now().plusSeconds(7200);
        return ready().compose(ignored -> deptBudget(deptId, month)).compose(account ->
                ledger.holds().createHold(new CreateHoldCommand(
                        LEDGER, "gw:media-hold:" + jobId, account.id(), ASSET,
                        estimatedCostNanoUsd, expiry, "GW_MEDIA_JOB", jobId,
                        "AI gateway media job hold " + jobId, new JsonObject()))
                        .map(Hold::id));
    }

    public Future<Long> settleMediaHold(long deptId, YearMonth month, String jobId, Long holdId,
                                        long holdAmount, long billedNanoUsd,
                                        long providerId, long upstreamCostNanoUsd) {
        long safeBilled = Math.max(0L, billedNanoUsd);
        long safeHold = Math.max(0L, holdAmount);
        long safeUpstream = Math.max(0L, upstreamCostNanoUsd);
        return ready().compose(ignored -> Future.all(
                deptBudget(deptId, month),
                account("SYS:INTERNAL_REVENUE", "内部收入", AccountType.REVENUE, Direction.CREDIT, null, null, OverdraftPolicy.ALLOW),
                account("SYS:UPSTREAM_COGS", "上游成本", AccountType.EXPENSE, Direction.DEBIT, null, null, OverdraftPolicy.ALLOW),
                vendorPayable(providerId)
        )).compose(all -> {
            Account deptAccount = all.resultAt(0);
            Account revenueAccount = all.resultAt(1);
            Account cogsAccount = all.resultAt(2);
            Account vendorAccount = all.resultAt(3);

            Future<Long> settleFuture;
            if (holdId != null) {
                if (safeBilled == 0) {
                    settleFuture = ledger.holds().settleHold(new SettleHoldCommand(
                            LEDGER, holdId, "gw:media-settle:" + jobId, 0L, List.of(),
                            "AI gateway media job settle (zero) " + jobId, new JsonObject(), "system"))
                            .map(Hold::settleTxId);
                } else if (safeBilled <= safeHold) {
                    settleFuture = ledger.holds().settleHold(new SettleHoldCommand(
                            LEDGER, holdId, "gw:media-settle:" + jobId, safeBilled,
                            List.of(new EntryCommand(revenueAccount.id(), ASSET, Direction.CREDIT, safeBilled)),
                            "AI gateway media job settle " + jobId, new JsonObject(), "system"))
                            .map(Hold::settleTxId);
                } else {
                    long excess = safeBilled - safeHold;
                    Future<Long> baseSettle = safeHold > 0
                            ? ledger.holds().settleHold(new SettleHoldCommand(
                                    LEDGER, holdId, "gw:media-settle:" + jobId, safeHold,
                                    List.of(new EntryCommand(revenueAccount.id(), ASSET, Direction.CREDIT, safeHold)),
                                    "AI gateway media job settle " + jobId, new JsonObject(), "system"))
                                    .map(Hold::settleTxId)
                            : ledger.holds().settleHold(new SettleHoldCommand(
                                    LEDGER, holdId, "gw:media-settle:" + jobId, 0L, List.of(),
                                    "AI gateway media job settle (zero) " + jobId, new JsonObject(), "system"))
                                    .map((Long) null);
                    settleFuture = baseSettle.compose(baseTxId -> ledger.posting().postTransaction(new PostTxCommand(
                            LEDGER, "gw:media-overflow:" + jobId, TxType.CONSUME,
                            List.of(new EntryCommand(deptAccount.id(), ASSET, Direction.DEBIT, excess),
                                    new EntryCommand(revenueAccount.id(), ASSET, Direction.CREDIT, excess)),
                            "GW_MEDIA_JOB", jobId, "AI gateway media job overflow " + jobId,
                            new JsonObject(), "system"))
                            .map(posting -> baseTxId != null ? baseTxId : posting.transaction().id()));
                }
            } else if (safeBilled > 0) {
                settleFuture = ledger.posting().postTransaction(new PostTxCommand(
                        LEDGER, "gw:media-consume:" + jobId, TxType.CONSUME,
                        List.of(new EntryCommand(deptAccount.id(), ASSET, Direction.DEBIT, safeBilled),
                                new EntryCommand(revenueAccount.id(), ASSET, Direction.CREDIT, safeBilled)),
                        "GW_MEDIA_JOB", jobId, "AI gateway media job consume " + jobId,
                        new JsonObject(), "system"))
                        .map(posting -> posting.transaction().id());
            } else {
                settleFuture = Future.succeededFuture(null);
            }

            return settleFuture.compose(txId -> {
                if (safeUpstream <= 0) return Future.succeededFuture(txId);
                return ledger.posting().postTransaction(new PostTxCommand(
                        LEDGER, "gw:media-cogs:" + jobId, TxType.COST_ACCRUAL,
                        List.of(new EntryCommand(cogsAccount.id(), ASSET, Direction.DEBIT, safeUpstream),
                                new EntryCommand(vendorAccount.id(), ASSET, Direction.CREDIT, safeUpstream)),
                        "GW_MEDIA_JOB", jobId, "AI gateway media job upstream COGS " + jobId,
                        new JsonObject(), "system"))
                        .map(ignored -> txId);
            });
        });
    }

    public Future<Void> voidMediaHold(String jobId, Long holdId, String reason) {
        if (holdId == null) return Future.succeededFuture();
        return ledger.holds().voidHold(new VoidHoldCommand(
                LEDGER, holdId, "gw:media-void:" + jobId,
                reason == null ? "AI gateway media job void " + jobId : reason))
                .recover(failure -> {
                    if (failure instanceof LedgerException err
                            && (err.code() == LedgerErrorCode.LEDGER_HOLD_INVALID_STATE
                            || err.code() == LedgerErrorCode.LEDGER_IDEMPOTENCY_CONFLICT)) {
                        return ledger.holds().getHold(LEDGER, holdId).compose(hold ->
                                hold.status() == HoldStatus.VOIDED || hold.status() == HoldStatus.EXPIRED
                                        ? Future.succeededFuture()
                                        : Future.failedFuture(failure));
                    }
                    return Future.failedFuture(failure);
                })
                .mapEmpty();
    }

    public static String accountCode(long deptId, YearMonth month) {
        return "DEPT:" + deptId + ":BUDGET:" + month.format(CYCLE);
    }

    public static long exactAmount(BigInteger amount) { return amount.longValueExact(); }
    public record Snapshot(long ledgerAccountId, long budgetLimitNanoUsd, String spentNanoUsd,
                           String frozenNanoUsd, String availableNanoUsd) {}
}
