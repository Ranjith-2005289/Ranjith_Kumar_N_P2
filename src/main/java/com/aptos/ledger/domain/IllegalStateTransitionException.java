package com.aptos.ledger.domain;

public class IllegalStateTransitionException extends RuntimeException {
    public IllegalStateTransitionException(String message) {
        super("Illegal state transition: " + message);
    }
}
