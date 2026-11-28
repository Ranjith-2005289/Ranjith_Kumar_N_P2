package com.aptos.ledger.domain;

/** A store's offline spending allowance on one card. {@code used <= granted} always holds. */
public record GiftCardLease(String cardId, String storeId, long grantedMinor, long usedMinor) {

    public GiftCardLease {
        if (grantedMinor < 0 || usedMinor < 0 || usedMinor > grantedMinor) {
            throw new IllegalArgumentException("invalid lease granted/used: " + grantedMinor + "/" + usedMinor);
        }
    }

    public long remainingMinor() {
        return grantedMinor - usedMinor;
    }

    public GiftCardLease topUp(long extraMinor) {
        return new GiftCardLease(cardId, storeId, Math.addExact(grantedMinor, extraMinor), usedMinor);
    }

    /** Spends as much of {@code amountMinor} as the lease still covers. */
    public GiftCardLease consume(long amountMinor) {
        return new GiftCardLease(cardId, storeId, grantedMinor, usedMinor + Math.min(amountMinor, remainingMinor()));
    }
}
