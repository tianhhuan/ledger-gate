package io.adminplatform.extension.ledger;

import io.ledger.core.model.Direction;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static io.adminplatform.extension.ledger.PostingRuleEngine.*;
import static io.adminplatform.extension.ledger.PostingRuleEngine.Mode.*;
import static io.ledger.core.model.Direction.*;
import static org.junit.jupiter.api.Assertions.*;

final class PostingRuleEngineTest {
    private static final Leg DEBIT_FULL = leg(1, DEBIT, FULL, null, null);
    private static final Leg CREDIT_FULL = leg(2, CREDIT, FULL, null, null);
    private static final Leg THIRD = ratio(2, 1, 3);
    private static final Leg REMAINDER_LEG = leg(5, CREDIT, REMAINDER, null, null);

    @Test void validatesBothSidesAndSortsByOrder() {
        assertEquals(List.of(DEBIT_FULL, CREDIT_FULL), validate(List.of(CREDIT_FULL, DEBIT_FULL)));
        assertEquals(3, validate(List.of(DEBIT_FULL, THIRD, ratio(3, 2, 3))).size());
        assertEquals(3, validate(List.of(DEBIT_FULL, ratio(2, 70, 100), REMAINDER_LEG)).size());
        assertEquals(5, validate(List.of(DEBIT_FULL, THIRD, ratio(3, 1, 3), ratio(4, 1, 3), REMAINDER_LEG)).size());
        assertEquals(3, validate(List.of(
                leg(1, DEBIT, RATIO, 1L, 2L), leg(3, DEBIT, REMAINDER, null, null), CREDIT_FULL)).size());
    }

    @Test void rejectsInvalidDefinitionsWithFieldPaths() {
        assertInvalid("legs", List.of(DEBIT_FULL, leg(2, DEBIT, REMAINDER, null, null)));
        assertInvalid("legs", List.of(DEBIT_FULL, CREDIT_FULL, ratio(3, 1, 3)));
        assertInvalid("legs", List.of(DEBIT_FULL, REMAINDER_LEG));
        assertInvalid("legs", List.of(DEBIT_FULL, THIRD, leg(3, CREDIT, REMAINDER, null, null), REMAINDER_LEG));
        assertInvalid("legs", List.of(DEBIT_FULL, THIRD));
        assertInvalid("legs", List.of(DEBIT_FULL, THIRD, ratio(3, 4, 5), REMAINDER_LEG));
        assertInvalid("legs/1/ratioNumerator", List.of(DEBIT_FULL, ratio(2, 2, 1)));
        assertInvalid("legs/1/ratioNumerator", List.of(DEBIT_FULL, ratio(2, 0, 1)));
        assertInvalid("legs/1/ratioDenominator", List.of(DEBIT_FULL, ratio(2, 1, -3)));
        assertInvalid("legs/1/ratioDenominator", List.of(DEBIT_FULL, leg(2, CREDIT, RATIO, 1L, null)));
        assertInvalid("legs/1/ratioNumerator", List.of(DEBIT_FULL, leg(2, CREDIT, FULL, 1L, null)));
        assertInvalid("legs/1/legOrder", List.of(DEBIT_FULL, leg(1, CREDIT, FULL, null, null)));
        assertInvalid("legs/1/legOrder", List.of(DEBIT_FULL, leg(0, CREDIT, FULL, null, null)));
        assertInvalid("legs/1/accountRef", List.of(DEBIT_FULL, new Leg(2, CREDIT, Resolver.PARAM, "3merchant", FULL, null, null, null)));
        assertInvalid("legs/1/accountRef", List.of(DEBIT_FULL, new Leg(2, CREDIT, Resolver.FIXED, "x".repeat(129), FULL, null, null, null)));
    }

    @Test void allocatesThirdsAndResolvesRemainderBeforeEmission() {
        var first = leg(2, CREDIT, REMAINDER, null, null);
        var rules = validate(List.of(DEBIT_FULL, first, ratio(3, 1, 3), ratio(4, 1, 3)));
        assertEquals(List.of(100L, 34L, 33L, 33L), amounts(split(rules, BigInteger.valueOf(100))));
        var last = validate(List.of(DEBIT_FULL, THIRD, ratio(3, 1, 3), REMAINDER_LEG));
        assertEquals(List.of(100L, 33L, 33L, 34L), amounts(split(last, BigInteger.valueOf(100))));
    }

    @Test void skipsZeroRatiosAndZeroRemainders() {
        var rules = validate(List.of(DEBIT_FULL, ratio(2, 10, 100), REMAINDER_LEG));
        var tiny = split(rules, BigInteger.ONE);
        assertEquals(List.of(1L, 1L), amounts(tiny));
        assertEquals(REMAINDER_LEG, tiny.entries().getLast().leg());
        assertEquals(1, tiny.skippedZeroLegs());
        var precise = split(validate(List.of(DEBIT_FULL, THIRD, ratio(3, 1, 3), ratio(4, 1, 3), REMAINDER_LEG)),
                BigInteger.valueOf(3));
        assertEquals(List.of(3L, 1L, 1L, 1L), amounts(precise));
        assertEquals(1, precise.skippedZeroLegs());
    }

    @Test void handlesLargeAmountsWithoutIntermediateOverflow() {
        var rules = validate(List.of(DEBIT_FULL, ratio(2, 3333, 10000), REMAINDER_LEG));
        var split = split(rules, positiveAmount("9000000000000000000", "amount"));
        assertEquals(List.of(9_000_000_000_000_000_000L, 2_999_700_000_000_000_000L, 6_000_300_000_000_000_000L),
                amounts(split));
        assertEquals(MAX_AMOUNT, positiveAmount(Long.toString(Long.MAX_VALUE), "amount"));
        assertThrows(Invalid.class, () -> positiveAmount("9223372036854775808", "amount"));
    }

    @Test void rejectsFractionalDustWithoutRemainder() {
        var rules = validate(List.of(DEBIT_FULL, THIRD, ratio(3, 2, 3)));
        var error = assertThrows(Invalid.class, () -> split(rules, BigInteger.valueOf(100)));
        assertEquals("amount", error.field());
        assertTrue(error.getMessage().contains("REMAINDER"));
    }

    @Test void substitutesLiteralMemosAndFallsBackWhenNoTemplateExists() {
        var templated = new Leg(2, CREDIT, Resolver.PARAM, "merchant.id", FULL, null, null,
                "{merchant.id} {amount} {ruleCode} {unknown}");
        assertEquals("$1\\store 10 fee {unknown}",
                memo(templated, Map.of("merchant.id", "$1\\store"), BigInteger.TEN, "fee", "request"));
        assertEquals("request", memo(DEBIT_FULL, Map.of(), BigInteger.TEN, "fee", "request"));
    }

    private static Leg ratio(int order, long numerator, long denominator) {
        return leg(order, CREDIT, RATIO, numerator, denominator);
    }

    private static Leg leg(int order, Direction direction, Mode mode, Long numerator, Long denominator) {
        return new Leg(order, direction, Resolver.FIXED, "account", mode,
                numerator == null ? null : BigInteger.valueOf(numerator),
                denominator == null ? null : BigInteger.valueOf(denominator), null);
    }

    private static List<Long> amounts(Split split) {
        return split.entries().stream().map(Allocation::amount).toList();
    }

    private static void assertInvalid(String field, List<Leg> legs) {
        assertEquals(field, assertThrows(Invalid.class, () -> validate(legs)).field());
    }
}
