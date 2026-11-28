package com.aptos.ledger.domain;

/**
 * PN-Counter state of one loyalty account: {@code pTotal} only ever grows with EARN events, {@code nTotal} only with
 * BURN events, so after per-event dedup the net balance {@code P - N} is independent of arrival order.
 * <p>Negative-balance policy: offline burns are always accepted (the points were already redeemed at the till); a
 * negative net balance marks the account {@link LoyaltyPolicyStatus#FROZEN_NEGATIVE} (logged as an alert) and it
 * returns to {@code ACTIVE} once the net balance is back at {@code >= 0}.
 */
public record LoyaltyPNCounter(long pTotal, long nTotal) {

    public LoyaltyPNCounter {
        if (pTotal < 0 || nTotal < 0) {
            throw new IllegalArgumentException("P/N totals must be >= 0");
        }
    }

    public long netBalance() {
        return Math.subtractExact(pTotal, nTotal);
    }

    public LoyaltyPolicyStatus policyStatus() {
        return netBalance() < 0 ? LoyaltyPolicyStatus.FROZEN_NEGATIVE : LoyaltyPolicyStatus.ACTIVE;
    }
}
