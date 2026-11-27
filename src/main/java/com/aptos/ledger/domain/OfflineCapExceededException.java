package com.aptos.ledger.domain;

public class OfflineCapExceededException extends RuntimeException {
    public OfflineCapExceededException(String cardId, long spentMinor, long requestedMinor, long capMinor) {
        super("Gift card " + cardId + " offline spend " + spentMinor + " + " + requestedMinor
                + " exceeds cap " + capMinor);
    }
}
