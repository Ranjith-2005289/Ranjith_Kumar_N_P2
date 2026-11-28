package com.aptos.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class GiftCardTest {

    private static GiftCard card(String id, long balanceMinor) {
        return new GiftCard(id, balanceMinor, 2500, 0, balanceMinor < 0 ? GiftCardStatus.OVERDRAWN : GiftCardStatus.ACTIVE);
    }

    @Test
    void onlineRedeemExactBalanceSucceeds() {
        GiftCard card = card("C1", 1000);
        RedemptionOutcome out = card.redeemOnline(1000);
        assertThat(out).isEqualTo(new RedemptionOutcome(1000, 0));
        assertThat(card.balanceMinor()).isZero();
        assertThat(card.status()).isEqualTo(GiftCardStatus.ACTIVE);
    }

    @Test
    void onlineRedeemNeverOverspends() {
        GiftCard card = card("C1", 1000);
        assertThatThrownBy(() -> card.redeemOnline(1001)).isInstanceOf(InsufficientFundsException.class);
        assertThat(card.balanceMinor()).isEqualTo(1000);
    }

    @Test
    void offlineWithinBalanceHasNoShortfall() {
        GiftCard card = card("C1", 1000);
        RedemptionOutcome out = card.recordOfflineRedemption(1000);
        assertThat(out.shortfallMinor()).isZero();
        assertThat(card.status()).isEqualTo(GiftCardStatus.ACTIVE);
    }

    /** Aptos worked example: $30 card, $25 offline cap, two offline stores each spend $25 => $20 overspend. */
    @Test
    void twoOfflineStoresEachWithinCapOverspendByTwentyDollars() {
        GiftCard card = card("C1", 3000);

        RedemptionOutcome storeX = card.recordOfflineRedemption(2500);
        RedemptionOutcome storeY = card.recordOfflineRedemption(2500);

        assertThat(storeX).isEqualTo(new RedemptionOutcome(2500, 0, false));
        assertThat(storeY).isEqualTo(new RedemptionOutcome(500, 2000, false)); // accepted, never rejected
        assertThat(card.balanceMinor()).isEqualTo(-2000);
        assertThat(card.overspendMinor()).isEqualTo(2000);          // the figure reported after reconnect
        assertThat(card.status()).isEqualTo(GiftCardStatus.OVERDRAWN);
    }

    @Test
    void overspendIsZeroUnlessOverdrawn() {
        GiftCard card = card("C1", 500);
        assertThat(card.overspendMinor()).isZero();
        card.recordOfflineRedemption(500);
        assertThat(card.overspendMinor()).isZero();   // exactly drained, not overspent
        card.recordOfflineRedemption(100);
        assertThat(card.overspendMinor()).isEqualTo(100);
    }

    @Test
    void singleOfflineRedemptionAboveCapIsAcceptedButFlagged() {
        GiftCard card = card("C1", 0);
        RedemptionOutcome out = card.recordOfflineRedemption(2501);
        assertThat(out.capExceeded()).isTrue();
        assertThat(out.shortfallMinor()).isEqualTo(2501);
        assertThat(card.balanceMinor()).isEqualTo(-2501);
        assertThat(card.status()).isEqualTo(GiftCardStatus.OVERDRAWN);
    }

    @Test
    void redemptionExactlyAtCapIsNotFlagged() {
        assertThat(card("C1", 0).recordOfflineRedemption(2500).capExceeded()).isFalse();
    }

    @Test
    void customCapDefinesTheViolationThreshold() {
        GiftCard card = new GiftCard("C1", 0, 1000, 0, GiftCardStatus.ACTIVE);
        assertThat(card.recordOfflineRedemption(1000).capExceeded()).isFalse();
        assertThat(card.recordOfflineRedemption(1001).capExceeded()).isTrue();
    }

    @Test
    void overdrawnCardDeclinesOnlineUntilReloadedToNonNegative() {
        GiftCard card = card("C1", 0);
        card.recordOfflineRedemption(1000);
        assertThatThrownBy(() -> card.redeemOnline(1)).isInstanceOf(InsufficientFundsException.class);

        card.load(500); // still -500
        assertThat(card.status()).isEqualTo(GiftCardStatus.OVERDRAWN);
        assertThatThrownBy(() -> card.redeemOnline(1)).isInstanceOf(InsufficientFundsException.class);

        card.load(1000); // +500
        assertThat(card.balanceMinor()).isEqualTo(500);
        assertThat(card.status()).isEqualTo(GiftCardStatus.ACTIVE);
        assertThat(card.redeemOnline(500).appliedMinor()).isEqualTo(500);
    }

    @Test
    void blockedCardDeclinesOnlineButStillAcceptsOfflineAndStaysBlocked() {
        GiftCard card = new GiftCard("C1", 1000, 2500, 0, GiftCardStatus.BLOCKED);
        assertThatThrownBy(() -> card.redeemOnline(1)).isInstanceOf(GiftCardBlockedException.class);
        card.recordOfflineRedemption(2000);
        assertThat(card.status()).isEqualTo(GiftCardStatus.BLOCKED);
        assertThat(card.balanceMinor()).isEqualTo(-1000);
    }

    @Test
    void rejectsNonPositiveAmounts() {
        GiftCard card = card("C1", 100);
        assertThatThrownBy(() -> card.redeemOnline(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> card.recordOfflineRedemption(-5)).isInstanceOf(IllegalArgumentException.class);
    }
}
