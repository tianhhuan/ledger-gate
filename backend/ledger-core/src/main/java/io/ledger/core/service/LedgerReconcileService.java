package io.ledger.core.service;

import io.ledger.core.model.ReconcileReport;
import io.vertx.core.Future;

public interface LedgerReconcileService {
    Future<ReconcileReport> reconcile(String ledgerCode);
}
