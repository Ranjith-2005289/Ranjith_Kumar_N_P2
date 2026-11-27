package com.aptos.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class GiftCardTest {

    @Test
    void onlineRedeemExactBalanceSucceeds() {
        GiftCard card = new GiftCard("C1", 1000);
        RedemptionOutcome out = card.redeemOnline(1000);
        assertThat(out).isEqualTo(new RedemptionOutcome(1000, 0));
        assertThat(card.balanceMinor()).isZero();
        assertThat(card.status()).isEqualTo(GiftCardStatus.ACTIVE);
    }

    @Test
    void onlineRedeemNeverOverspends() {
        GiftCard card = new GiftCard("C1", 1000);
        assertThatThrownBy(() -> card.redeemOnline(1001)).isInstanceOf(InsufficientFundsException.class);
        assertThat(card.balanceMinor()).isEqualTo(1000);
    }

    @Test
    void offlineWithinBalanceHasNoShortfall() {
        GiftCard card = new GiftCard("C1", 1000);
        RedemptionOutcome out = card.recordOfflineRedemption(1000);
        assertThat(out.shortfallMinor()).isZero();
        assertThat(card.status()).isEqualTo(GiftCardStatus.ACTIVE);
    }

    @Test
    void offlineOverspendIsBoundedAndFlagsOverdrawn() {
        GiftCard card = new GiftCard("C1", 1000);
        card.redeemOnline(900);                                  // balance 100
        RedemptionOutcome out = card.recordOfflineRedemption(2000); // within 2500 cap
        assertThat(out).isEqualTo(new RedemptionOutcome(100, 1900));
        assertThat(card.balanceMinor()).isEqualTo(-1900);
        assertThat(card.balanceMinor()).isGreaterThanOrEqualTo(-card.offlineCapMinor());
        assertThat(card.status()).isEqualTo(GiftCardStatus.OVERDRAWN);
    }

    @Test
    void worstCaseBalanceIsExactlyMinusCap() {
        GiftCard card = new GiftCard("C1", 0);
        RedemptionOutcome out = card.recordOfflineRedemption(2500);
        assertThat(out).isEqualTo(new RedemptionOutcome(0, 2500));
        assertThat(card.balanceMinor()).isEqualTo(-2500);
    }

    @Test
    void cumulativeOfflineSpendCannotExceedCap() {
        GiftCard card = new GiftCard("C1", 0);
        card.recordOfflineRedemption(2000);
        assertThatThrownBy(() -> card.recordOfflineRedemption(501))
                .isInstanceOf(OfflineCapExceededException.class);
        assertThat(card.balanceMinor()).isEqualTo(-2000);
        card.recordOfflineRedemption(500); // exactly at cap is allowed
        assertThat(card.balanceMinor()).isEqualTo(-2500);
    }

    @Test
    void overdrawnCardRejectsOnlineRedemptionAndRecoversAfterLoad() {
        GiftCard card = new GiftCard("C1", 0);
        card.recordOfflineRedemption(1000);
        assertThatThrownBy(() -> card.redeemOnline(1)).isInstanceOf(InsufficientFundsException.class);
        card.load(1500);
        assertThat(card.balanceMinor()).isEqualTo(500);
        assertThat(card.status()).isEqualTo(GiftCardStatus.ACTIVE);
    }

    @Test
    void blockedCardRejectsRedemptions() {
        GiftCard card = new GiftCard("C1", 1000);
        card.block();
        assertThatThrownBy(() -> card.redeemOnline(1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> card.recordOfflineRedemption(1)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void customCapIsEnforced() {
        GiftCard card = new GiftCard("C1", 0, 1000, 0, GiftCardStatus.ACTIVE);
        assertThatThrownBy(() -> card.recordOfflineRedemption(1001))
                .isInstanceOf(OfflineCapExceededException.class);
    }

    @Test
    void rejectsNonPositiveAmounts() {
        GiftCard card = new GiftCard("C1", 100);
        assertThatThrownBy(() -> card.redeemOnline(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> card.recordOfflineRedemption(-5)).isInstanceOf(IllegalArgumentException.class);
    }
}
