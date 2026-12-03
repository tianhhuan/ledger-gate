package io.ledger.core;

import io.ledger.core.internal.MySqlLedger;
import io.ledger.core.service.*;
import io.vertx.sqlclient.Pool;

/** Reactive ledger over a caller-owned MySQL pool. */
public final class LedgerFacade {
    private final MySqlLedger ledger;

    public LedgerFacade(Pool pool) {
        ledger = new MySqlLedger(pool);
    }

    public LedgerAssetService assets() { return ledger.assets(); }
    public LedgerAccountService accounts() { return ledger.accounts(); }
    public LedgerPostingService posting() { return ledger.posting(); }
    public LedgerHoldService holds() { return ledger.holds(); }
    public LedgerReconcileService reconciliation() { return ledger.reconciliation(); }
}
