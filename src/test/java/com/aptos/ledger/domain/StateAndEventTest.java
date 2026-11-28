package com.aptos.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class StateAndEventTest {

    @Test
    void transactionTransitions() {
        assertThat(TransactionStatus.COMPLETED.transitionTo(TransactionStatus.VOIDED))
                .isEqualTo(TransactionStatus.VOIDED);
        assertThat(TransactionStatus.COMPLETED.canTransitionTo(TransactionStatus.RETURNED)).isTrue();
        assertThatThrownBy(() -> TransactionStatus.VOIDED.transitionTo(TransactionStatus.RETURNED))
                .isInstanceOf(IllegalStateTransitionException.class);
        assertThat(TransactionStatus.RETURNED.allowedNext()).isEmpty();
    }

    @Test
    void storeDayCanOnlyCloseOnce() {
        assertThat(StoreDayStatus.OPEN.canTransitionTo(StoreDayStatus.CLOSED)).isTrue();
        assertThat(StoreDayStatus.CLOSED.canTransitionTo(StoreDayStatus.OPEN)).isFalse();
        assertThat(StoreDayStatus.CLOSED.canTransitionTo(StoreDayStatus.CLOSED)).isFalse();
        assertThat(StoreDayStatus.OPEN.acceptsDirectPostings()).isTrue();
        assertThat(StoreDayStatus.CLOSED.acceptsDirectPostings()).isFalse();
    }

    @Test
    void eventsRoundTripPolymorphicallyThroughJson() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PosEvent original = new PosEvent.GiftCardRedeemEvent("C1", 500, RedemptionMode.OFFLINE);
        String json = mapper.writeValueAsString(original);
        assertThat(json).contains("\"type\":\"GIFT_CARD_REDEEM\"");
        assertThat(mapper.readValue(json, PosEvent.class)).isEqualTo(original);

        PosEvent sale = mapper.readValue("{\"type\":\"SALE\",\"txnId\":\"T1\",\"amountMinor\":1999}", PosEvent.class);
        assertThat(sale).isEqualTo(new PosEvent.SaleEvent("T1", 1999));
    }

    @Test
    void eventsValidateInvariants() {
        assertThatThrownBy(() -> new PosEvent.SaleEvent("T1", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PosEvent.VoidEvent(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PosEvent.SaleEvent("T1", -5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PosEvent.ReturnEvent("T1", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PosEvent.GiftCardLoadEvent("C1", -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PosEvent.LoyaltyEarnEvent("U1", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PosEvent.LoyaltyBurnEvent("U1", -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void absurdAmountsAreRejectedBeforeTheyCanOverflowSqlTotals() {
        assertThat(new PosEvent.SaleEvent("T1", PosEvent.MAX_AMOUNT_MINOR).amountMinor())
                .isEqualTo(PosEvent.MAX_AMOUNT_MINOR);
        assertThatThrownBy(() -> new PosEvent.SaleEvent("T1", Long.MAX_VALUE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("<=");
        assertThatThrownBy(() -> new PosEvent.LoyaltyEarnEvent("U1", PosEvent.MAX_AMOUNT_MINOR + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void giftCardLoadCarriesAnOptionalOverspendLimitThroughJson() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PosEvent plain = mapper.readValue("{\"type\":\"GIFT_CARD_LOAD\",\"cardId\":\"C1\",\"amountMinor\":500}", PosEvent.class);
        PosEvent limited = mapper.readValue(
                "{\"type\":\"GIFT_CARD_LOAD\",\"cardId\":\"C1\",\"amountMinor\":500,\"overspendLimitMinor\":0}", PosEvent.class);

        assertThat(plain).isEqualTo(new PosEvent.GiftCardLoadEvent("C1", 500));
        assertThat(limited).isEqualTo(new PosEvent.GiftCardLoadEvent("C1", 500, 0L));
        assertThat(mapper.readValue(mapper.writeValueAsString(limited), PosEvent.class)).isEqualTo(limited);
        assertThatThrownBy(() -> new PosEvent.GiftCardLoadEvent("C1", 500, -1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PosEvent.GiftCardLoadEvent("C1", 500, PosEvent.MAX_AMOUNT_MINOR + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
