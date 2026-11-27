package com.aptos.ledger.domain;

public class GiftCardBlockedException extends RuntimeException {
    public GiftCardBlockedException(String cardId) {
        super("Gift card " + cardId + " is BLOCKED");
    }
}
