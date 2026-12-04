package io.adminplatform.extension.ledger;

import io.ledger.core.model.Direction;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;

final class LedgerPeriodCalculator {
    enum Type { DAILY, MONTHLY }

    record Window(Instant start, Instant end) {}

    record Asset(String code, int scale, String symbol) {}

    record Amounts(BigInteger opening, BigInteger debit, BigInteger credit, BigInteger closing) {}

    record Balance(long accountId, String accountCode, String accountName, String accountType,
                   Direction normalSide, Asset asset, Amounts amounts, long entryCount) {}

    record Total(Asset asset, BigInteger openingDebit, BigInteger openingCredit, BigInteger debit,
                 BigInteger credit, BigInteger closingDebit, BigInteger closingCredit) {
        boolean balanced() {
            return openingDebit.equals(openingCredit) && debit.equals(credit) && closingDebit.equals(closingCredit);
        }

        Total add(Total other) {
            return new Total(asset, openingDebit.add(other.openingDebit), openingCredit.add(other.openingCredit),
                    debit.add(other.debit), credit.add(other.credit), closingDebit.add(other.closingDebit),
                    closingCredit.add(other.closingCredit));
        }
    }

    private LedgerPeriodCalculator() {}

    static Window window(Type type, String key, Instant now) {
        String pattern = type == Type.DAILY ? "[0-9]{4}-[0-9]{2}-[0-9]{2}" : "[0-9]{4}-[0-9]{2}";
        if (!key.matches(pattern)) throw new IllegalArgumentException("Invalid " + type + " period key");
        LocalDate start;
        LocalDate end;
        try {
            start = type == Type.DAILY ? LocalDate.parse(key) : YearMonth.parse(key).atDay(1);
            end = type == Type.DAILY ? start.plusDays(1) : start.plusMonths(1);
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("Invalid " + type + " period key", invalid);
        }
        if (start.getYear() < 1000 || end.getYear() > 9999)
            throw new IllegalArgumentException("Period is outside the supported calendar range");
        Instant first = start.atStartOfDay().toInstant(ZoneOffset.UTC);
        if (first.isAfter(now)) throw new IllegalArgumentException("Cannot close a future period");
        return new Window(first, end.atStartOfDay().toInstant(ZoneOffset.UTC));
    }

    static Amounts amounts(Direction side, BigInteger openingDebit, BigInteger openingCredit,
                           BigInteger debit, BigInteger credit) {
        BigInteger opening = openingDebit.subtract(openingCredit);
        BigInteger change = debit.subtract(credit);
        if (side == Direction.CREDIT) {
            opening = opening.negate();
            change = change.negate();
        }
        return new Amounts(opening, debit, credit, opening.add(change));
    }

    static List<Total> totals(List<Balance> balances) {
        var totals = new LinkedHashMap<String, Total>();
        for (Balance balance : balances) {
            Amounts a = balance.amounts();
            boolean debit = balance.normalSide() == Direction.DEBIT;
            BigInteger zero = BigInteger.ZERO;
            var total = new Total(balance.asset(), debit ? a.opening() : zero, debit ? zero : a.opening(),
                    a.debit(), a.credit(), debit ? a.closing() : zero, debit ? zero : a.closing());
            totals.merge(balance.asset().code(), total, Total::add);
        }
        return List.copyOf(totals.values());
    }

    static boolean balanced(List<Total> totals) {
        return totals.stream().allMatch(Total::balanced);
    }
}
