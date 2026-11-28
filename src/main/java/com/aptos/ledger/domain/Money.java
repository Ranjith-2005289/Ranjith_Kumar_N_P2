package com.aptos.ledger.domain;

/** Immutable, overflow-safe money amount in minor units (e.g. cents). No floating point anywhere. */
public record Money(long minorUnits) implements Comparable<Money> {

    public static Money ofMinor(long minorUnits) {
        return new Money(minorUnits);
    }

    /** Throws {@link ArithmeticException} instead of silently wrapping. */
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

    @Override
    public int compareTo(Money other) {
        return Long.compare(minorUnits, other.minorUnits);
    }
}
