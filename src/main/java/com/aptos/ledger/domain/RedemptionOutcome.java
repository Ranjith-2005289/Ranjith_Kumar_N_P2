package com.aptos.ledger.domain;

/**
 * Split of a redemption: {@code appliedMinor} covered by real balance, {@code shortfallMinor} is the deficit
 * incurred, {@code capExceeded} marks an offline policy violation ({@code CAP_EXCEEDED_OFFLINE}).
 */
public record RedemptionOutcome(long appliedMinor, long shortfallMinor, boolean capExceeded) {
    public static final String CAP_EXCEEDED_FLAG = "CAP_EXCEEDED_OFFLINE";

    public RedemptionOutcome {
        if (appliedMinor < 0 || shortfallMinor < 0) {
            throw new IllegalArgumentException("applied/shortfall must be >= 0");
        }
    }

    public RedemptionOutcome(long appliedMinor, long shortfallMinor) {
        this(appliedMinor, shortfallMinor, false);
    }

    public long totalMinor() {
        return appliedMinor + shortfallMinor;
    }
}
