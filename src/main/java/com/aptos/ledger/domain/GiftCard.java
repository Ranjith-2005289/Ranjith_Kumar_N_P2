package com.aptos.ledger.domain;

/**
 * Gift card aggregate.
 * <ul>
 *   <li>Online redemption is linearizable (caller holds the row lock): never overspends.</li>
 *   <li>Offline redemption was already approved at the terminal, so it is applied in full but
 *       bounded: cumulative offline spend &le; {@code offlineCapMinor}, hence balance &ge; {@code -offlineCapMinor}
 *       (given a non-negative starting balance).</li>
 * </ul>
 */
public class GiftCard {

    public static final long DEFAULT_OFFLINE_CAP_MINOR = 2500;

    private final String cardId;
    private final long offlineCapMinor;
    private long balanceMinor;
    private long offlineSpentMinor;
    private GiftCardStatus status;

    public GiftCard(String cardId, long balanceMinor) {
        this(cardId, balanceMinor, DEFAULT_OFFLINE_CAP_MINOR, 0, balanceMinor < 0 ? GiftCardStatus.OVERDRAWN : GiftCardStatus.ACTIVE);
    }

    public GiftCard(String cardId, long balanceMinor, long offlineCapMinor, long offlineSpentMinor, GiftCardStatus status) {
        if (cardId == null || cardId.isBlank()) {
            throw new IllegalArgumentException("cardId must not be blank");
        }
        if (offlineCapMinor < 0 || offlineSpentMinor < 0 || offlineSpentMinor > offlineCapMinor) {
            throw new IllegalArgumentException("invalid offline cap/spent: " + offlineSpentMinor + "/" + offlineCapMinor);
        }
        this.cardId = cardId;
        this.balanceMinor = balanceMinor;
        this.offlineCapMinor = offlineCapMinor;
        this.offlineSpentMinor = offlineSpentMinor;
        this.status = java.util.Objects.requireNonNull(status, "status");
    }

    public void load(long amountMinor) {
        requirePositive(amountMinor);
        balanceMinor = Math.addExact(balanceMinor, amountMinor);
        if (status == GiftCardStatus.OVERDRAWN && balanceMinor >= 0) {
            status = GiftCardStatus.ACTIVE;
        }
    }

    /** Linearizable online redemption; zero overspend. */
    public RedemptionOutcome redeemOnline(long amountMinor) {
        requirePositive(amountMinor);
        if (status == GiftCardStatus.BLOCKED) {
            throw new IllegalStateException("Gift card " + cardId + " is BLOCKED");
        }
        if (balanceMinor < amountMinor) {
            throw new InsufficientFundsException(cardId, balanceMinor, amountMinor);
        }
        balanceMinor -= amountMinor;
        return new RedemptionOutcome(amountMinor, 0);
    }

    /**
     * Applies an already-approved offline redemption. Balance may go down to {@code -offlineCapMinor};
     * the portion not backed by real balance is reported as {@code shortfallMinor} and the card is
     * flagged {@link GiftCardStatus#OVERDRAWN}.
     *
     * @throws OfflineCapExceededException if cumulative offline spend would exceed the cap
     */
    public RedemptionOutcome recordOfflineRedemption(long amountMinor) {
        requirePositive(amountMinor);
        if (status == GiftCardStatus.BLOCKED) {
            throw new IllegalStateException("Gift card " + cardId + " is BLOCKED");
        }
        if (offlineSpentMinor + amountMinor > offlineCapMinor) {
            throw new OfflineCapExceededException(cardId, offlineSpentMinor, amountMinor, offlineCapMinor);
        }
        long backed = Math.min(amountMinor, Math.max(balanceMinor, 0));
        long shortfall = amountMinor - backed;
        balanceMinor -= amountMinor;
        offlineSpentMinor += amountMinor;
        if (balanceMinor < 0) {
            status = GiftCardStatus.OVERDRAWN;
        }
        return new RedemptionOutcome(backed, shortfall);
    }

    /** Starts a new offline sync window. */
    public void resetOfflineWindow() {
        offlineSpentMinor = 0;
    }

    public void block() {
        status = GiftCardStatus.BLOCKED;
    }

    private static void requirePositive(long amountMinor) {
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amountMinor must be positive, was " + amountMinor);
        }
    }

    public String cardId() { return cardId; }
    public long balanceMinor() { return balanceMinor; }
    public long offlineCapMinor() { return offlineCapMinor; }
    public long offlineSpentMinor() { return offlineSpentMinor; }
    public GiftCardStatus status() { return status; }
}
