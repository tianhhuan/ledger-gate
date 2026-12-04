package io.ledger.core.internal;

import io.ledger.core.service.*;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlConnection;

public final class MySqlLedger {
    private final Assets assets;
    private final Accounts accounts;
    private final PostingService posting;
    private final Holds holds;
    private final Reconciliation reconciliation;

    public MySqlLedger(Pool pool) {
        this(TxRunner.ofPool(pool));
    }

    public MySqlLedger(SqlConnection connection) {
        this(TxRunner.ofConnection(connection));
    }

    private MySqlLedger(TxRunner runner) {
        assets = new Assets(runner);
        accounts = new Accounts(runner);
        posting = new PostingService(runner);
        holds = new Holds(runner);
        reconciliation = new Reconciliation(runner);
    }

    public LedgerAssetService assets() { return assets; }
    public LedgerAccountService accounts() { return accounts; }
    public LedgerPostingService posting() { return posting; }
    public LedgerHoldService holds() { return holds; }
    public LedgerReconcileService reconciliation() { return reconciliation; }
}
