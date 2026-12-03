package io.ledger.core.command;

import io.ledger.core.model.TxType;
import java.time.Instant;

public record TransactionQuery(String ledgerCode, TxType txType, String bizType, String bizRefId,
                               int page, int pageSize, Instant postedFrom, Instant postedTo) {
    public TransactionQuery(String ledgerCode, TxType txType, String bizType, String bizRefId, int page, int pageSize) {
        this(ledgerCode, txType, bizType, bizRefId, page, pageSize, null, null);
    }
}
