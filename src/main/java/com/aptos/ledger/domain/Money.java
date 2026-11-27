package com.aptos.ledger.domain;

/** Immutable money value in minor units (e.g. cents). No floating point anywhere. */
public record Money(long minorUnits) implements Comparable<Money> {

    public static final Money ZERO = new Money(0);

    public static Money ofMinor(long minorUnits) {
        return new Money(minorUnits);
    }

    /** Overflow-safe: throws {@link ArithmeticException} instead of wrapping. */
    public Money add(Money other) {
        return new Money(Math.addExact(minorUnits, other.minorUnits));
    }

    public Money subtract(Money other) {
        return new Money(Math.subtractExact(minorUnits, other.minorUnits));
    }

    public Money negate() {
        return new Money(Math.negateExact(minorUnits));
    }

    public boolean isNegative() {
        return minorUnits < 0;
    }

    public boolean isZero() {
        return minorUnits == 0;
    }

    @Override
    public int compareTo(Money other) {
        return Long.compare(minorUnits, other.minorUnits);
    }

    @Override
    public String toString() {
        long abs = Math.abs(minorUnits % 100);
        String sign = minorUnits < 0 ? "-" : "";
        return sign + Math.abs(minorUnits / 100) + "." + (abs < 10 ? "0" : "") + abs;
    }
}
