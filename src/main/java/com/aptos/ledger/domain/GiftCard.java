package com.aptos.ledger.domain;

import java.util.Objects;

/**
 * Gift card aggregate.
 * <ul>
 *   <li>Offline spending is bounded by <b>leases</b> (escrow): a store may only spend what the ledger leased it out of
 *       {@code balance + overspendLimit}, so total overspend can never exceed {@code overspendLimit}.</li>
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
    private long overspendLimitMinor;
    private Money balance;
    private long offlineSpentMinor;
    private GiftCardStatus status;

    public GiftCard(String cardId, long balanceMinor, long offlineCapMinor, long offlineSpentMinor, GiftCardStatus status,
                    long overspendLimitMinor) {
        if (cardId == null || cardId.isBlank()) {
            throw new IllegalArgumentException("cardId must not be blank");
        }
        if (overspendLimitMinor < 0) {
            throw new IllegalArgumentException("overspendLimitMinor must be >= 0, was " + overspendLimitMinor);
        }
        if (offlineCapMinor < 0 || offlineSpentMinor < 0) {
            throw new IllegalArgumentException("invalid offline cap/spent: " + offlineSpentMinor + "/" + offlineCapMinor);
        }
        this.cardId = cardId;
        this.balance = Money.ofMinor(balanceMinor);
        this.offlineCapMinor = offlineCapMinor;
        this.overspendLimitMinor = overspendLimitMinor;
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

    /**
     * Escrow: how much of {@code requestedMinor} the ledger may lease to an offline store. The card's pool is
     * {@code balance + overspendLimit}; leases that are still unspent ({@code unusedLeasesMinor}) are already
     * promised, so the grant is {@code min(requested, pool - unusedLeases)}, never negative.
     */
    public long leasableMinor(long requestedMinor, long unusedLeasesMinor) {
        requirePositive(requestedMinor);
        long poolLeft = Math.subtractExact(Math.addExact(balance.minorUnits(), overspendLimitMinor), unusedLeasesMinor);
        return Math.max(0, Math.min(requestedMinor, poolLeft));
    }

    /**
     * True if an online redemption of {@code amountMinor} still leaves every unspent lease fully covered
     * ({@code balance - amount + overspendLimit >= unusedLeases}); otherwise the funds belong to offline stores.
     */
    public boolean leavesLeasesCovered(long amountMinor, long unusedLeasesMinor) {
        long poolAfter = Math.addExact(Math.subtractExact(balance.minorUnits(), amountMinor), overspendLimitMinor);
        return poolAfter >= unusedLeasesMinor;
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
    public long overspendLimitMinor() { return overspendLimitMinor; }

    /** Only legal while no lease has been granted (the caller checks), otherwise promised funds could be uncovered. */
    public void changeOverspendLimit(long newLimitMinor) {
        if (newLimitMinor < 0) {
            throw new IllegalArgumentException("overspendLimitMinor must be >= 0, was " + newLimitMinor);
        }
        this.overspendLimitMinor = newLimitMinor;
    }
    public long offlineSpentMinor() { return offlineSpentMinor; }
    public GiftCardStatus status() { return status; }
}
