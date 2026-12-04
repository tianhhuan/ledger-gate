package io.ledger.core;

import io.ledger.core.internal.MySqlLedger;
import io.ledger.core.service.*;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlConnection;
import java.util.Objects;

/** Reactive ledger over a caller-owned MySQL pool or external connection. */
public final class LedgerFacade {
    private final MySqlLedger ledger;

    public LedgerFacade(Pool pool) {
        ledger = new MySqlLedger(pool);
    }

    private LedgerFacade(MySqlLedger ledger) {
        this.ledger = ledger;
    }

    /**
     * Returns a lightweight view bound to an external {@link SqlConnection} so callers can compose
     * ledger reads and writes into their own local transaction without starting, committing, or rolling back.
     */
    public LedgerFacade withConnection(SqlConnection connection) {
        Objects.requireNonNull(connection, "connection");
        return new LedgerFacade(new MySqlLedger(connection));
    }

    public LedgerAssetService assets() { return ledger.assets(); }
    public LedgerAccountService accounts() { return ledger.accounts(); }
    public LedgerPostingService posting() { return ledger.posting(); }
    public LedgerHoldService holds() { return ledger.holds(); }
    public LedgerReconcileService reconciliation() { return ledger.reconciliation(); }
}
