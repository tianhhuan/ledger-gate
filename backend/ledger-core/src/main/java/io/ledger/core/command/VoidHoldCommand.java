package io.ledger.core.command;

public record VoidHoldCommand(String ledgerCode, long holdId, String idempotencyKey, String memo) {
    public VoidHoldCommand(String ledgerCode, long holdId) {
        this(ledgerCode, holdId, null, null);
    }
}
