package io.ledger.core.model;

import java.util.List;

public record Posting(LedgerTx transaction, List<LedgerEntry> entries) {
    public Posting {
        entries = List.copyOf(entries);
    }
}
