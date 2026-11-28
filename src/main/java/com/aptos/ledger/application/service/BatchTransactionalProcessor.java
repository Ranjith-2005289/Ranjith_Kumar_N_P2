package com.aptos.ledger.application.service;

import com.aptos.ledger.application.handler.EventHandlerRegistry;
import com.aptos.ledger.application.port.EventStoreRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.RedemptionRow;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.application.port.LedgerLockRepository;
import com.aptos.ledger.application.port.ParkedReturnRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardLeaseEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardLoadEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardRedeemEvent;
import com.aptos.ledger.domain.PosEvent.ReturnEvent;
import com.aptos.ledger.domain.PosEvent.VoidEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.SortedSet;
import java.util.TreeSet;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * One atomic, SERIALIZABLE transaction per batch: readers either see the whole batch or none of it.
 * Kept in its own bean so {@link BatchIngestionService} can retry through the transactional proxy.
 */
@Component
public class BatchTransactionalProcessor {

    private final EventStoreRepository eventStore;
    private final EventHandlerRegistry registry;
    private final GiftCardRepository giftCards;
    private final LedgerLockRepository ledgerLock;
    private final ParkedReturnRepository parkedReturns;
    private final GiftCardRedemptionRepository redemptions;

    public BatchTransactionalProcessor(EventStoreRepository eventStore, EventHandlerRegistry registry,
                                       GiftCardRepository giftCards, LedgerLockRepository ledgerLock,
                                       ParkedReturnRepository parkedReturns, GiftCardRedemptionRepository redemptions) {
        this.redemptions = redemptions;
        this.eventStore = eventStore;
        this.registry = registry;
        this.giftCards = giftCards;
        this.ledgerLock = ledgerLock;
        this.parkedReturns = parkedReturns;
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public BatchResult process(List<? extends EventEnvelope<? extends PosEvent>> batch) {
        ledgerLock.lockShared();

        // Lock every touched gift card up front in sorted order => no lock-order deadlocks between batches.
        SortedSet<String> cardIds = new TreeSet<>();
        for (EventEnvelope<? extends PosEvent> env : batch) {
            switch (env.payload()) {
                case GiftCardLoadEvent e -> cardIds.add(e.cardId());
                case GiftCardRedeemEvent e -> cardIds.add(e.cardId());
                case GiftCardLeaseEvent e -> cardIds.add(e.cardId());
                default -> { }
            }
        }
        cardIds.forEach(giftCards::ensureExists);
        giftCards.lockAllForUpdate(cardIds);

        int applied = 0;
        int duplicates = 0;
        int parked = 0;
        Set<UUID> redeemEventIds = new LinkedHashSet<>();
        for (EventEnvelope<? extends PosEvent> env : batch) {
            if (env.payload() instanceof GiftCardRedeemEvent) {
                redeemEventIds.add(env.eventId());
            }
            if (!eventStore.insertIfAbsent(env)) {
                duplicates++;       // duplicate: skip ALL side effects
                continue;
            }
            registry.dispatch(env);
            applied++;
            if ((env.payload() instanceof VoidEvent || env.payload() instanceof ReturnEvent)
                    && parkedReturns.existsByEventId(env.eventId())) {
                parked++;
            }
        }
        return new BatchResult(batch.get(0).batchId(), batch.size(), applied, duplicates, parked,
                redemptionOutcomes(redeemEventIds));
    }

    /** The decision recorded for each redeem event (a replayed event returns its original outcome), card rows locked. */
    private List<RedemptionResult> redemptionOutcomes(Set<UUID> redeemEventIds) {
        if (redeemEventIds.isEmpty()) {
            return List.of();
        }
        Map<UUID, RedemptionRow> rows = new HashMap<>();
        redemptions.findByEventIds(redeemEventIds).forEach(r -> rows.put(r.eventId(), r));
        Map<String, Long> balances = new HashMap<>();
        List<RedemptionResult> out = new ArrayList<>();
        for (UUID id : redeemEventIds) {
            RedemptionRow r = rows.get(id);
            long balance = balances.computeIfAbsent(r.cardId(), c -> giftCards.findById(c).orElseThrow().balanceMinor());
            out.add(new RedemptionResult(id, r.cardId(), r.outcome(), r.reason(), r.flag(), r.shortfallMinor(), balance));
        }
        return out;
    }
}
