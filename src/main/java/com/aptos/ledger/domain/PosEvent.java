package com.aptos.ledger.domain;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.Objects;

/**
 * Closed hierarchy of POS events. The only framework coupling in {@code domain/} is the
 * Jackson annotations (annotations only, no runtime dependency on a mapper).
 * The JSON discriminator values equal the {@code event_log.event_type} column values.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = PosEvent.SaleEvent.class, name = "SALE"),
        @JsonSubTypes.Type(value = PosEvent.VoidEvent.class, name = "VOID"),
        @JsonSubTypes.Type(value = PosEvent.ReturnEvent.class, name = "RETURN"),
        @JsonSubTypes.Type(value = PosEvent.GiftCardLoadEvent.class, name = "GIFT_CARD_LOAD"),
        @JsonSubTypes.Type(value = PosEvent.GiftCardRedeemEvent.class, name = "GIFT_CARD_REDEEM"),
        @JsonSubTypes.Type(value = PosEvent.LoyaltyEarnEvent.class, name = "LOYALTY_EARN"),
        @JsonSubTypes.Type(value = PosEvent.LoyaltyBurnEvent.class, name = "LOYALTY_BURN")
})
public sealed interface PosEvent {

    record SaleEvent(String txnId, long amountMinor) implements PosEvent {
        public SaleEvent {
            requireText(txnId, "txnId");
            requirePositive(amountMinor, "amountMinor");
        }
    }

    record VoidEvent(String refTxnId) implements PosEvent {
        public VoidEvent {
            requireText(refTxnId, "refTxnId");
        }
    }

    record ReturnEvent(String refTxnId, long amountMinor) implements PosEvent {
        public ReturnEvent {
            requireText(refTxnId, "refTxnId");
            requirePositive(amountMinor, "amountMinor");
        }
    }

    record GiftCardLoadEvent(String cardId, long amountMinor) implements PosEvent {
        public GiftCardLoadEvent {
            requireText(cardId, "cardId");
            requirePositive(amountMinor, "amountMinor");
        }
    }

    record GiftCardRedeemEvent(String cardId, long amountMinor, RedemptionMode mode) implements PosEvent {
        public GiftCardRedeemEvent {
            requireText(cardId, "cardId");
            requirePositive(amountMinor, "amountMinor");
            Objects.requireNonNull(mode, "mode");
        }
    }

    record LoyaltyEarnEvent(String customerId, long points) implements PosEvent {
        public LoyaltyEarnEvent {
            requireText(customerId, "customerId");
            requirePositive(points, "points");
        }
    }

    record LoyaltyBurnEvent(String customerId, long points) implements PosEvent {
        public LoyaltyBurnEvent {
            requireText(customerId, "customerId");
            requirePositive(points, "points");
        }
    }

    private static void requireText(String v, String name) {
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    private static void requirePositive(long v, String name) {
        if (v <= 0) {
            throw new IllegalArgumentException(name + " must be positive, was " + v);
        }
    }
}
