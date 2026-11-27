package com.aptos.ledger.domain;

import java.util.Set;

/** State pattern: COMPLETED is the only non-terminal state. */
public enum TransactionStatus {
    COMPLETED,
    VOIDED,
    RETURNED;

    public Set<TransactionStatus> allowedNext() {
        return this == COMPLETED ? Set.of(VOIDED, RETURNED) : Set.of();
    }

    public boolean canTransitionTo(TransactionStatus next) {
        return allowedNext().contains(next);
    }

    public TransactionStatus transitionTo(TransactionStatus next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateTransitionException("Transaction " + this + " -> " + next);
        }
        return next;
    }

    public boolean isTerminal() {
        return allowedNext().isEmpty();
    }
}
