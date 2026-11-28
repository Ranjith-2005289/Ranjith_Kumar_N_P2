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
    }
}
