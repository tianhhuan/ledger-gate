package io.ledger.core.internal;

import io.ledger.core.model.ReconcileReport;
import io.ledger.core.model.ReconcileReport.AccountMismatch;
import io.ledger.core.model.ReconcileReport.TrialBalance;
import io.ledger.core.service.LedgerReconcileService;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import java.util.ArrayList;

import static io.ledger.core.internal.LedgerSql.*;

final class Reconciliation implements LedgerReconcileService {
    private final Pool pool;

    Reconciliation(Pool pool) {
        this.pool = pool;
    }

    @Override
    public Future<ReconcileReport> reconcile(String ledgerCode) {
        return checked(() -> {
            text(ledgerCode, 64, "ledgerCode");
            // All three checks use the same statement snapshot, even under READ COMMITTED.
            return query(pool, """
                    WITH account_balances AS (
                        SELECT e.account_id, SUM(CASE WHEN e.direction = a.normal_side THEN e.amount ELSE -e.amount END) AS expected
                        FROM ledger_account a JOIN ledger_entry e ON e.account_id = a.id AND e.ledger_code = a.ledger_code
                        WHERE a.ledger_code = ? GROUP BY e.account_id
                    ), open_holds AS (
                        SELECT account_id, SUM(hold_amount) AS expected
                        FROM ledger_hold WHERE ledger_code = ? AND status = 'OPEN' GROUP BY account_id
                    )
                    SELECT 'TRIAL' AS kind, asset_code, NULL AS account_id,
                        SUM(CASE WHEN direction = 'DEBIT' THEN amount ELSE 0 END) AS actual,
                        SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE 0 END) AS expected
                    FROM ledger_entry WHERE ledger_code = ? GROUP BY asset_code
                    UNION ALL
                    SELECT 'BALANCE', a.asset_code, a.id, a.balance, COALESCE(b.expected, 0)
                    FROM ledger_account a LEFT JOIN account_balances b ON b.account_id = a.id
                    WHERE a.ledger_code = ? AND a.balance <> COALESCE(b.expected, 0)
                    UNION ALL
                    SELECT 'FROZEN', a.asset_code, a.id, a.frozen, COALESCE(h.expected, 0)
                    FROM ledger_account a LEFT JOIN open_holds h ON h.account_id = a.id
                    WHERE a.ledger_code = ? AND a.frozen <> COALESCE(h.expected, 0)
                    ORDER BY kind, asset_code, account_id
                    """, ledgerCode, ledgerCode, ledgerCode, ledgerCode, ledgerCode).map(result -> {
                var trials = new ArrayList<TrialBalance>();
                var balances = new ArrayList<AccountMismatch>();
                var frozen = new ArrayList<AccountMismatch>();
                for (var row : result) {
                    String asset = row.getString("asset_code");
                    var actual = row.getBigDecimal("actual").toBigIntegerExact();
                    var expected = row.getBigDecimal("expected").toBigIntegerExact();
                    String kind = row.getString("kind");
                    if ("TRIAL".equals(kind)) {
                        trials.add(new TrialBalance(asset, actual, expected));
                    } else {
                        var mismatch = new AccountMismatch(row.getLong("account_id"), asset, actual.longValueExact(), expected);
                        ("BALANCE".equals(kind) ? balances : frozen).add(mismatch);
                    }
                }
                return new ReconcileReport(ledgerCode, trials, balances, frozen);
            });
        });
    }
}
