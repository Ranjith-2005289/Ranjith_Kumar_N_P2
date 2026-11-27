package com.aptos.ledger.domain;

/** OPEN -> CLOSED only. A CLOSED day is immutable; late events become forward adjustments. */
public enum StoreDayStatus {
    OPEN,
    CLOSED;

    public boolean canTransitionTo(StoreDayStatus next) {
        return this == OPEN && next == CLOSED;
    }

    public StoreDayStatus transitionTo(StoreDayStatus next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateTransitionException("StoreDay " + this + " -> " + next);
        }
        return next;
    }

    public boolean acceptsDirectPostings() {
        return this == OPEN;
    }
}
