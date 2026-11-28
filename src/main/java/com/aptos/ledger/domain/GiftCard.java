package com.aptos.ledger.domain;

import java.util.Objects;

/**
 * Gift card aggregate.
 * <ul>
 *   <li>Online redemption is linearizable (caller holds the row lock): never overspends.</li>
 *   <li>Offline redemption was already approved at a terminal (the customer left with the goods), so it is
 *       <b>always accepted</b>. Several offline stores may each legitimately spend up to the per-terminal cap
 *       during one outage, so the balance can go negative; the uncovered amount is the shortfall and the card is
 *       flagged {@link GiftCardStatus#OVERDRAWN}. A single offline redemption above the cap is accepted but
 *       flagged as a policy violation ({@link RedemptionOutcome#capExceeded()}).</li>
 * </ul>
 */
public class GiftCard {

    private final String cardId;
    private final long offlineCapMinor;
    private Money balance;
    private long offlineSpentMinor;
    private GiftCardStatus status;

    public GiftCard(String cardId, long balanceMinor, long offlineCapMinor, long offlineSpentMinor, GiftCardStatus status) {
        if (cardId == null || cardId.isBlank()) {
            throw new IllegalArgumentException("cardId must not be blank");
        }
        if (offlineCapMinor < 0 || offlineSpentMinor < 0) {
            throw new IllegalArgumentException("invalid offline cap/spent: " + offlineSpentMinor + "/" + offlineCapMinor);
        }
        this.cardId = cardId;
        this.balance = Money.ofMinor(balanceMinor);
        this.offlineCapMinor = offlineCapMinor;
        this.offlineSpentMinor = offlineSpentMinor;
        this.status = Objects.requireNonNull(status, "status");
    }

    public void load(long amountMinor) {
        requirePositive(amountMinor);
        balance = balance.add(Money.ofMinor(amountMinor));
        if (status == GiftCardStatus.OVERDRAWN && !balance.isNegative()) {
            status = GiftCardStatus.ACTIVE;
        }
    }

    /** Linearizable online redemption; zero overspend. Declined while OVERDRAWN (balance is negative). */
    public RedemptionOutcome redeemOnline(long amountMinor) {
        requirePositive(amountMinor);
        Money amount = Money.ofMinor(amountMinor);
        if (status == GiftCardStatus.BLOCKED) {
            throw new GiftCardBlockedException(cardId);
        }
        if (status == GiftCardStatus.OVERDRAWN || balance.compareTo(amount) < 0) {
            throw new InsufficientFundsException(cardId, balance.minorUnits(), amountMinor);
        }
        balance = balance.subtract(amount);
        return new RedemptionOutcome(amountMinor, 0);
    }

    /**
     * Applies an already-approved offline redemption. Never rejects. {@code appliedMinor} is the part covered by
     * real balance, {@code shortfallMinor} the exact deficit this redemption added.
     */
    public RedemptionOutcome recordOfflineRedemption(long amountMinor) {
        requirePositive(amountMinor);
        boolean capExceeded = amountMinor > offlineCapMinor;
        long backed = Math.min(amountMinor, Math.max(balance.minorUnits(), 0));
        long shortfall = amountMinor - backed;
        balance = balance.subtract(Money.ofMinor(amountMinor));
        offlineSpentMinor = Math.addExact(offlineSpentMinor, amountMinor);
        if (balance.isNegative() && status == GiftCardStatus.ACTIVE) {
            status = GiftCardStatus.OVERDRAWN;
        }
        return new RedemptionOutcome(backed, shortfall, capExceeded);
    }

    /** How far the card is overdrawn (0 if it is not): the amount to report after offline stores reconnect. */
    public long overspendMinor() {
        return balance.isNegative() ? balance.negate().minorUnits() : 0;
    }

    private static void requirePositive(long amountMinor) {
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amountMinor must be positive, was " + amountMinor);
        }
    }

    public String cardId() { return cardId; }
    public long balanceMinor() { return balance.minorUnits(); }
    public long offlineCapMinor() { return offlineCapMinor; }
    public long offlineSpentMinor() { return offlineSpentMinor; }
    public GiftCardStatus status() { return status; }
}
