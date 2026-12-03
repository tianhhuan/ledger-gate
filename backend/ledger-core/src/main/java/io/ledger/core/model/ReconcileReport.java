package io.ledger.core.model;

import java.math.BigInteger;
import java.util.List;

public record ReconcileReport(String ledgerCode, List<TrialBalance> trialBalances,
                              List<AccountMismatch> balanceMismatches, List<AccountMismatch> frozenMismatches) {
    public ReconcileReport {
        trialBalances = List.copyOf(trialBalances);
        balanceMismatches = List.copyOf(balanceMismatches);
        frozenMismatches = List.copyOf(frozenMismatches);
    }

    public boolean balanced() {
        return trialBalances.stream().allMatch(TrialBalance::balanced)
                && balanceMismatches.isEmpty() && frozenMismatches.isEmpty();
    }

    public record TrialBalance(String assetCode, BigInteger debit, BigInteger credit) {
        public boolean balanced() {
            return debit.equals(credit);
        }
    }

    public record AccountMismatch(long accountId, String assetCode, long actual, BigInteger expected) {}
}
