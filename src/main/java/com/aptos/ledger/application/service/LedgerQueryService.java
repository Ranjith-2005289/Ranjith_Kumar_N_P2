package com.aptos.ledger.application.service;

import com.aptos.ledger.application.port.DayAdjustmentRepository;
import com.aptos.ledger.application.port.DayAdjustmentRepository.DayAdjustment;
import com.aptos.ledger.application.port.EventStoreRepository;
import com.aptos.ledger.application.port.GiftCardLeaseRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.RedemptionRow;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.application.port.LoyaltyRepository;
import com.aptos.ledger.application.port.ParkedReturnRepository;
import com.aptos.ledger.application.port.ParkedReturnRepository.ParkedRow;
import com.aptos.ledger.application.port.StoreDayRepository;
import com.aptos.ledger.application.port.StoreDayRepository.StoreDayRow;
import com.aptos.ledger.application.port.TransactionRepository;
import com.aptos.ledger.application.port.TransactionRepository.TxnRow;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.GiftCardLease;
import com.aptos.ledger.domain.GiftCardStatus;
import com.aptos.ledger.domain.LoyaltyPNCounter;
import com.aptos.ledger.domain.LoyaltyPolicyStatus;
import com.aptos.ledger.domain.RedemptionOutcome;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read side. Each call runs in one REPEATABLE READ read-only transaction (a single snapshot), so a response that
 * combines several queries can never straddle a batch commit: readers see whole batches or none.
 */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class LedgerQueryService {

    public record StoreDayView(String storeId, LocalDate businessDay, String status, long totalMinor, String closeHash,
                               List<DayAdjustment> adjustmentsAppliedToThisDay,
                               List<DayAdjustment> adjustmentsOriginatingFromThisDay) {}

    public record StoreTotalsView(String storeId, long netTotalMinor, List<StoreDayRow> days) {}

    public record EventSummary(UUID eventId, String type, String storeId, Instant occurredAt) {}

    public record TransactionView(TxnRow transaction, List<EventSummary> history) {}

    /** {@code overspendMinor}: how far the card is overdrawn (0 if not): the figure to report after offline stores sync. */
    public record GiftCardView(String cardId, long balanceMinor, long overspendMinor, GiftCardStatus status,
                               long offlineCapMinor, long offlineSpentMinor, long totalShortfallMinor,
                               List<RedemptionRow> redemptions, long overspendLimitMinor, List<GiftCardLease> leases) {}

    public record LoyaltyView(String customerId, long pTotal, long nTotal, long netBalance,
                              LoyaltyPolicyStatus policyStatus) {}

    public record OverdrawnCard(String cardId, long balanceMinor, long totalShortfallMinor) {}

    public record ExceptionsView(List<ParkedRow> unresolvedParkedReturns, List<OverdrawnCard> overdrawnGiftCards,
                                 List<RedemptionRow> capExceededOfflineRedemptions) {}

    private final StoreDayRepository storeDays;
    private final DayAdjustmentRepository adjustments;
    private final TransactionRepository transactions;
    private final EventStoreRepository eventStore;
    private final GiftCardRepository giftCards;
    private final GiftCardRedemptionRepository redemptions;
    private final GiftCardLeaseRepository leaseRepo;
    private final LoyaltyRepository loyalty;
    private final ParkedReturnRepository parked;

    public LedgerQueryService(StoreDayRepository storeDays, DayAdjustmentRepository adjustments,
                              TransactionRepository transactions, EventStoreRepository eventStore,
                              GiftCardRepository giftCards, GiftCardRedemptionRepository redemptions,
                              GiftCardLeaseRepository leaseRepo, LoyaltyRepository loyalty,
                              ParkedReturnRepository parked) {
        this.storeDays = storeDays;
        this.adjustments = adjustments;
        this.transactions = transactions;
        this.eventStore = eventStore;
        this.giftCards = giftCards;
        this.redemptions = redemptions;
        this.leaseRepo = leaseRepo;
        this.loyalty = loyalty;
        this.parked = parked;
    }

    public StoreDayView storeDay(String storeId, LocalDate day) {
        StoreDayRow row = storeDays.find(storeId, day)
                .orElseThrow(() -> new NotFoundException("Store day", storeId + "/" + day));
        return new StoreDayView(storeId, day, row.status().name(), row.totalMinor(), row.closeHash(),
                adjustments.findByAppliedDay(storeId, day), adjustments.findByOriginDay(storeId, day));
    }

    public StoreTotalsView storeTotals(String storeId) {
        List<StoreDayRow> days = storeDays.findByStore(storeId);
        if (days.isEmpty()) {
            throw new NotFoundException("Store", storeId);
        }
        return new StoreTotalsView(storeId, days.stream().mapToLong(StoreDayRow::totalMinor).sum(), days);
    }

    public TransactionView transaction(String txnId) {
        TxnRow txn = transactions.findById(txnId).orElseThrow(() -> new NotFoundException("Transaction", txnId));
        List<EventSummary> history = eventStore.findForTransaction(txnId).stream()
                .map(e -> new EventSummary(e.eventId(), e.eventType(), e.storeId(), e.occurredAt())).toList();
        return new TransactionView(txn, history);
    }

    public GiftCardView giftCard(String cardId) {
        GiftCard card = giftCards.findById(cardId).orElseThrow(() -> new NotFoundException("Gift card", cardId));
        List<RedemptionRow> rows = redemptions.findByCard(cardId);
        return new GiftCardView(card.cardId(), card.balanceMinor(), card.overspendMinor(), card.status(), card.offlineCapMinor(),
                card.offlineSpentMinor(), rows.stream().mapToLong(RedemptionRow::shortfallMinor).sum(), rows,
                card.overspendLimitMinor(), leaseRepo.findByCard(cardId));
    }

    public LoyaltyView loyalty(String customerId) {
        return loyalty.find(customerId)
                .map(r -> {
                    LoyaltyPNCounter counter = new LoyaltyPNCounter(r.pTotal(), r.nTotal());
                    return new LoyaltyView(r.customerId(), counter.pTotal(), counter.nTotal(), counter.netBalance(),
                            counter.policyStatus());
                })
                .orElseThrow(() -> new NotFoundException("Loyalty account", customerId));
    }

    public ExceptionsView exceptions() {
        List<OverdrawnCard> overdrawn = giftCards.findByStatus(GiftCardStatus.OVERDRAWN).stream()
                .map(c -> new OverdrawnCard(c.cardId(), c.balanceMinor(),
                        redemptions.findByCard(c.cardId()).stream().mapToLong(RedemptionRow::shortfallMinor).sum()))
                .toList();
        return new ExceptionsView(parked.findAllUnresolved(), overdrawn,
                redemptions.findByFlag(RedemptionOutcome.CAP_EXCEEDED_FLAG));
    }
}
