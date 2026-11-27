package com.aptos.ledger.domain;

/**
 * PN-Counter: earn only grows P, burn only grows N, so applying a set of (deduplicated) events
 * in any order yields the same {@code netBalance = P - N}. A negative net balance freezes the account.
 */
public class LoyaltyPNCounter {

    private long pTotal;
    private long nTotal;

    public LoyaltyPNCounter() {
        this(0, 0);
    }

    public LoyaltyPNCounter(long pTotal, long nTotal) {
        if (pTotal < 0 || nTotal < 0) {
            throw new IllegalArgumentException("P/N totals must be >= 0");
        }
        this.pTotal = pTotal;
        this.nTotal = nTotal;
    }

    public void earn(long points) {
        requirePositive(points);
        pTotal = Math.addExact(pTotal, points);
    }

    public void burn(long points) {
        requirePositive(points);
        nTotal = Math.addExact(nTotal, points);
    }

    public long netBalance() {
        return Math.subtractExact(pTotal, nTotal);
    }

    public LoyaltyPolicyStatus policyStatus() {
        return netBalance() < 0 ? LoyaltyPolicyStatus.FROZEN_NEGATIVE : LoyaltyPolicyStatus.ACTIVE;
    }

    public long pTotal() { return pTotal; }
    public long nTotal() { return nTotal; }

    private static void requirePositive(long points) {
        if (points <= 0) {
            throw new IllegalArgumentException("points must be positive, was " + points);
        }
    }
}
