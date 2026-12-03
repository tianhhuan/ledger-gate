package io.ledger.core.model;

import java.time.Instant;

public record LedgerEntry(long id, long txId, String ledgerCode, long accountId, String assetCode,
                          Direction direction, long amount, long balanceAfter, Instant createdAt) {}
