package io.adminplatform.extension.ledger;

import io.ledger.core.model.Direction;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class PostingRuleEngine {
    static final BigInteger MAX_AMOUNT = BigInteger.valueOf(Long.MAX_VALUE);
    private static final Pattern PARAM_KEY = Pattern.compile("[a-zA-Z][a-zA-Z0-9_.-]{0,63}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-zA-Z][a-zA-Z0-9_.-]{0,63})}");

    enum Resolver { FIXED, PARAM }
    enum Mode { FULL, RATIO, REMAINDER }

    record Leg(int order, Direction direction, Resolver resolver, String accountRef, Mode mode,
               BigInteger numerator, BigInteger denominator, String memoTemplate) {}
    record Allocation(Leg leg, long amount) {}
    record Split(List<Allocation> entries, int skippedZeroLegs) {}

    static final class Invalid extends RuntimeException {
        private final String field;

        Invalid(String field, String message) {
            super(message);
            this.field = field;
        }

        String field() {
            return field;
        }
    }

    private PostingRuleEngine() {}

    static BigInteger positiveAmount(String value, String field) {
        if (value != null && value.length() <= 19 && value.matches("[1-9][0-9]*")) {
            var amount = new BigInteger(value);
            if (amount.compareTo(MAX_AMOUNT) <= 0) return amount;
        }
        throw new Invalid(field, "Amount must be a positive signed 64-bit integer");
    }

    static List<Leg> validate(List<Leg> legs) {
        require(legs.size() >= 2, "legs", "At least two legs are required");
        var orders = new HashSet<Integer>();
        for (int index = 0; index < legs.size(); index++) {
            Leg leg = legs.get(index);
            String field = "legs/" + index + "/";
            require(leg.order() > 0 && orders.add(leg.order()), field + "legOrder", "Leg order must be positive and unique");
            boolean validRef = leg.resolver() == Resolver.PARAM ? PARAM_KEY.matcher(leg.accountRef()).matches()
                    : !leg.accountRef().isBlank() && length(leg.accountRef()) <= 128;
            require(validRef, field + "accountRef", "Invalid account code or parameter key");
            if (leg.mode() == Mode.RATIO) {
                require(validRatioPart(leg.denominator()), field + "ratioDenominator",
                        "Ratio denominator must be a positive signed 64-bit integer");
                require(validRatioPart(leg.numerator()) && leg.numerator().compareTo(leg.denominator()) <= 0,
                        field + "ratioNumerator", "Ratio numerator must be positive and at most the denominator");
            } else {
                require(leg.numerator() == null, field + "ratioNumerator", "Only RATIO legs take a numerator");
                require(leg.denominator() == null, field + "ratioDenominator", "Only RATIO legs take a denominator");
            }
        }
        for (Direction side : Direction.values()) {
            validateSide(side, legs.stream().filter(leg -> leg.direction() == side).toList());
        }
        return legs.stream().sorted(Comparator.comparingInt(Leg::order)).toList();
    }

    private static boolean validRatioPart(BigInteger part) {
        return part != null && part.signum() > 0 && part.compareTo(MAX_AMOUNT) <= 0;
    }

    private static void validateSide(Direction side, List<Leg> legs) {
        require(!legs.isEmpty(), "legs", side + " requires at least one leg");
        if (legs.stream().anyMatch(leg -> leg.mode() == Mode.FULL)) {
            require(legs.size() == 1, "legs", side + " FULL must be the only leg on its side");
            return;
        }
        long remainders = legs.stream().filter(leg -> leg.mode() == Mode.REMAINDER).count();
        require(remainders <= 1 && remainders < legs.size(), "legs", side + " requires RATIO legs and at most one REMAINDER");
        BigInteger numerator = BigInteger.ZERO;
        BigInteger denominator = BigInteger.ONE;
        for (Leg leg : legs) {
            if (leg.mode() != Mode.RATIO) continue;
            BigInteger shared = denominator.gcd(leg.denominator());
            BigInteger factor = leg.denominator().divide(shared);
            numerator = numerator.multiply(factor).add(leg.numerator().multiply(denominator.divide(shared)));
            denominator = denominator.multiply(factor);
            require(numerator.compareTo(denominator) <= 0, "legs", side + " ratios must not exceed 1");
            BigInteger gcd = numerator.gcd(denominator);
            numerator = numerator.divide(gcd);
            denominator = denominator.divide(gcd);
        }
        require(remainders == 1 || numerator.equals(denominator), "legs", side + " ratios must sum to 1 without a REMAINDER");
    }

    // Rules are validated at write time. The remainder is resolved after all ratios, regardless of leg order.
    static Split split(List<Leg> legs, BigInteger amount) {
        require(validRatioPart(amount), "amount", "Amount must be a positive signed 64-bit integer");
        var amounts = new HashMap<Integer, BigInteger>();
        for (Direction side : Direction.values()) {
            BigInteger allocated = BigInteger.ZERO;
            Leg remainder = null;
            for (Leg leg : legs) {
                if (leg.direction() != side) continue;
                if (leg.mode() == Mode.REMAINDER) {
                    remainder = leg;
                    continue;
                }
                BigInteger part = leg.mode() == Mode.FULL ? amount : amount.multiply(leg.numerator()).divide(leg.denominator());
                amounts.put(leg.order(), part);
                allocated = allocated.add(part);
            }
            if (remainder != null) {
                BigInteger part = amount.subtract(allocated);
                require(part.signum() >= 0, "amount", side + " allocation exceeds the input amount");
                amounts.put(remainder.order(), part);
                allocated = allocated.add(part);
            }
            require(allocated.equals(amount), "amount", side + " has an unallocated remainder. Add a REMAINDER leg or adjust the amount");
        }
        var entries = new ArrayList<Allocation>();
        for (Leg leg : legs) {
            BigInteger part = amounts.get(leg.order());
            if (part.signum() > 0) entries.add(new Allocation(leg, part.longValueExact()));
        }
        return new Split(List.copyOf(entries), legs.size() - entries.size());
    }

    static String memo(Leg leg, Map<String, String> params, BigInteger amount, String ruleCode, String fallback) {
        if (leg.memoTemplate() == null) return fallback;
        return PLACEHOLDER.matcher(leg.memoTemplate()).replaceAll(match -> {
            String key = match.group(1);
            String value = switch (key) {
                case "amount" -> amount.toString();
                case "ruleCode" -> ruleCode;
                default -> params.getOrDefault(key, match.group());
            };
            return java.util.regex.Matcher.quoteReplacement(value);
        });
    }

    static int length(String value) {
        return value.codePointCount(0, value.length());
    }

    private static void require(boolean condition, String field, String message) {
        if (!condition) throw new Invalid(field, message);
    }
}
