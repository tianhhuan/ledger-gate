package io.ledger.core.model;

public record StatementEntry(LedgerEntry entry, TxType txType, String bizType, String bizRefId, String memo) {}
