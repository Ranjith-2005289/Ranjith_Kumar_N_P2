package com.aptos.ledger.domain;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.time.LocalDate;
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
        @JsonSubTypes.Type(value = PosEvent.LoyaltyBurnEvent.class, name = "LOYALTY_BURN"),
        @JsonSubTypes.Type(value = PosEvent.DayCloseEvent.class, name = "DAY_CLOSE"),
        @JsonSubTypes.Type(value = PosEvent.GiftCardLeaseEvent.class, name = "GIFT_CARD_LEASE")
})
public sealed interface PosEvent {

    /** Discriminator, equal to the JSON {@code type} and the {@code event_log.event_type} column. */
    default String eventType() {
        return switch (this) {
            case SaleEvent e -> "SALE";
            case VoidEvent e -> "VOID";
            case ReturnEvent e -> "RETURN";
            case GiftCardLoadEvent e -> "GIFT_CARD_LOAD";
            case GiftCardRedeemEvent e -> "GIFT_CARD_REDEEM";
            case LoyaltyEarnEvent e -> "LOYALTY_EARN";
            case LoyaltyBurnEvent e -> "LOYALTY_BURN";
            case DayCloseEvent e -> "DAY_CLOSE";
            case GiftCardLeaseEvent e -> "GIFT_CARD_LEASE";
        };
    }

    /**
     * Internal control event: closing a business day is itself logged so a rebuild replays it at the exact same
     * position in the stream (store comes from the envelope).
     */
    record DayCloseEvent(LocalDate businessDay) implements PosEvent {
        public DayCloseEvent {
            Objects.requireNonNull(businessDay, "businessDay");
        }
    }

    /**
     * Internal control event: a store asks the ledger for an offline balance lease on a card (the store comes from
     * the envelope). Logged so a rebuild replays every grant in order; the grant itself is computed by the handler.
     */
    record GiftCardLeaseEvent(String cardId, long requestedMinor) implements PosEvent {
        public GiftCardLeaseEvent {
            requireText(cardId, "cardId");
            requirePositive(requestedMinor, "requestedMinor");
        }
    }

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

    /**
     * {@code overspendLimitMinor} (optional) sets this card's hard offline overspend limit; when absent the
     * configured {@code ledger.gift-card.default-overspend-limit-minor} applies.
     */
    record GiftCardLoadEvent(String cardId, long amountMinor, Long overspendLimitMinor) implements PosEvent {
        public GiftCardLoadEvent {
            requireText(cardId, "cardId");
            requirePositive(amountMinor, "amountMinor");
            if (overspendLimitMinor != null && (overspendLimitMinor < 0 || overspendLimitMinor > MAX_AMOUNT_MINOR)) {
                throw new IllegalArgumentException(
                        "overspendLimitMinor must be between 0 and " + MAX_AMOUNT_MINOR + ", was " + overspendLimitMinor);
            }
        }

        public GiftCardLoadEvent(String cardId, long amountMinor) {
            this(cardId, amountMinor, null);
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

    /**
     * Upper bound for any single amount/points value (10^12 minor units). The projections add these in SQL
     * (bigint), so an unbounded value could overflow a running total and fail the whole batch with a 500 on
     * every retry; rejecting it at the edge turns that poison batch into a clean 400.
     */
    long MAX_AMOUNT_MINOR = 1_000_000_000_000L;

    private static void requirePositive(long v, String name) {
        if (v <= 0) {
            throw new IllegalArgumentException(name + " must be positive, was " + v);
        }
        if (v > MAX_AMOUNT_MINOR) {
            throw new IllegalArgumentException(name + " must be <= " + MAX_AMOUNT_MINOR + ", was " + v);
        }
    }
}
