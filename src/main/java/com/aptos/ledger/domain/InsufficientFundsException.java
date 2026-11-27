package com.aptos.ledger.domain;

public class InsufficientFundsException extends RuntimeException {
    public InsufficientFundsException(String cardId, long balanceMinor, long requestedMinor) {
        super("Gift card " + cardId + " has balance " + balanceMinor + " < requested " + requestedMinor);
    }
}
