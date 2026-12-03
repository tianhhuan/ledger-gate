package io.ledger.core.model;

import io.vertx.core.json.JsonObject;
import java.time.Instant;

public record LedgerTx(long id, String ledgerCode, String idempotencyKey, TxType txType,
                       String bizType, String bizRefId, Long reversalOfTxId, String payloadHash,
                       String memo, JsonObject metadata, String createdBy, Instant postedAt, Long reversedByTxId) {
    public LedgerTx(long id, String ledgerCode, String idempotencyKey, TxType txType,
                    String bizType, String bizRefId, Long reversalOfTxId, String payloadHash,
                    String memo, JsonObject metadata, String createdBy, Instant postedAt) {
        this(id, ledgerCode, idempotencyKey, txType, bizType, bizRefId, reversalOfTxId, payloadHash,
                memo, metadata, createdBy, postedAt, null);
    }
}
