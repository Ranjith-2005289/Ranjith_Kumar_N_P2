package com.aptos.ledger.domain;

/** OPEN -> CLOSED only. A CLOSED day is immutable; late events become forward adjustments. */
public enum StoreDayStatus {
    OPEN,
    CLOSED;

    public boolean canTransitionTo(StoreDayStatus next) {
        return this == OPEN && next == CLOSED;
    }

    public boolean acceptsDirectPostings() {
        return this == OPEN;
    }
}
