package io.adminplatform.extension.ledger;

import io.ledger.core.model.Direction;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

import static io.adminplatform.extension.ledger.LedgerPeriodCalculator.*;
import static java.math.BigInteger.ZERO;
import static org.junit.jupiter.api.Assertions.*;

final class LedgerPeriodCalculatorTest {
    private static final Instant NOW = instant("2026-12-15");
    private static final Asset POINT = new Asset("POINT", 0, "P");
    private static final Asset CASH = new Asset("CASH", 2, "¥");

    @Test void parsesUtcCalendarBoundariesAndRejectsInvalidOrFutureKeys() {
        assertEquals(new Window(instant("2024-02-29"), instant("2024-03-01")), window(Type.DAILY, "2024-02-29", NOW));
        assertEquals(new Window(instant("2024-02-01"), instant("2024-03-01")), window(Type.MONTHLY, "2024-02", NOW));
        assertEquals(new Window(instant("2026-12-01"), instant("2027-01-01")), window(Type.MONTHLY, "2026-12", NOW));
        assertEquals(new Window(NOW, instant("2026-12-16")), window(Type.DAILY, "2026-12-15", NOW));
        for (String invalid : List.of("2026-02-30", "2026-02-29", "2026-2-03", "2026-12", "2026-12-16"))
            assertThrows(IllegalArgumentException.class, () -> window(Type.DAILY, invalid, NOW), invalid);
        for (String invalid : List.of("2026-13", "2026-12-01", "2027-01"))
            assertThrows(IllegalArgumentException.class, () -> window(Type.MONTHLY, invalid, NOW), invalid);
    }

    @Test void computesSignedOpeningAndClosingForBothNormalSides() {
        assertEquals(new Amounts(n(7), n(2), n(11), n(-2)), amounts(Direction.DEBIT, n(10), n(3), n(2), n(11)));
        assertEquals(new Amounts(n(-7), n(2), n(11), n(2)), amounts(Direction.CREDIT, n(10), n(3), n(2), n(11)));
    }

    @Test void aggregatesExactBalancesByAssetAndDetectsIndependentMismatches() {
        var big = new BigInteger("18446744073709551616000000");
        var plus = amounts(Direction.DEBIT, big, ZERO, big, ZERO);
        var minus = amounts(Direction.CREDIT, ZERO, big, ZERO, big);
        var debit = balance(Direction.DEBIT, POINT, plus);
        var credit = balance(Direction.CREDIT, POINT, minus);
        var cash = balance(Direction.DEBIT, CASH, amounts(Direction.DEBIT, ZERO, ZERO, n(1), ZERO));
        var totals = totals(List.of(debit, credit, cash));
        assertEquals(List.of(POINT, CASH), totals.stream().map(Total::asset).toList());
        assertEquals(new Total(POINT, big, big, big, big, big.add(big), big.add(big)), totals.getFirst());
        assertTrue(totals.getFirst().balanced());
        assertFalse(balanced(totals));
        assertTrue(balanced(totals(List.of(debit, credit))));
        assertTrue(balanced(totals(List.of())));
        assertFalse(new Total(CASH, n(1), ZERO, ZERO, ZERO, ZERO, ZERO).balanced());
        assertFalse(new Total(CASH, ZERO, ZERO, ZERO, ZERO, n(1), ZERO).balanced());
    }

    private static Balance balance(Direction side, Asset asset, Amounts amounts) {
        return new Balance(1, "test", "Test", "ASSET", side, asset, amounts, 1);
    }

    private static BigInteger n(long value) { return BigInteger.valueOf(value); }
    private static Instant instant(String date) { return Instant.parse(date + "T00:00:00Z"); }
}
