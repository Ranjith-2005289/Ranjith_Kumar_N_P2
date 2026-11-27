package com.aptos.ledger.domain;

/** Split of a redemption: {@code appliedMinor} covered by real balance, {@code shortfallMinor} is bounded loss. */
public record RedemptionOutcome(long appliedMinor, long shortfallMinor) {
    public RedemptionOutcome {
        if (appliedMinor < 0 || shortfallMinor < 0) {
            throw new IllegalArgumentException("applied/shortfall must be >= 0");
        }
    }

    public long totalMinor() {
        return appliedMinor + shortfallMinor;
    }
}
