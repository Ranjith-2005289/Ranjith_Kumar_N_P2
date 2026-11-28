package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.GiftCardLeaseRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.Outcome;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.RedemptionRow;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.GiftCardBlockedException;
import com.aptos.ledger.domain.GiftCardLease;
import com.aptos.ledger.domain.GiftCardStatus;
import com.aptos.ledger.domain.InsufficientFundsException;
import com.aptos.ledger.domain.PosEvent.GiftCardRedeemEvent;
import com.aptos.ledger.domain.RedemptionMode;
import com.aptos.ledger.domain.RedemptionOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class GiftCardRedeemHandler implements EventHandler<GiftCardRedeemEvent> {

    static final String FUNDS_LEASED_REASON = "FUNDS_LEASED_TO_OFFLINE_STORES";

    private static final Logger log = LoggerFactory.getLogger(GiftCardRedeemHandler.class);

    private final GiftCardRepository cards;
    private final GiftCardRedemptionRepository redemptions;
    private final GiftCardLeaseRepository leases;

    public GiftCardRedeemHandler(GiftCardRepository cards, GiftCardRedemptionRepository redemptions,
                                 GiftCardLeaseRepository leases) {
        this.cards = cards;
        this.redemptions = redemptions;
        this.leases = leases;
    }

    @Override
    public Class<GiftCardRedeemEvent> supportedType() {
        return GiftCardRedeemEvent.class;
    }

    @Override
    public void handle(EventEnvelope<GiftCardRedeemEvent> env) {
        GiftCardRedeemEvent e = env.payload();
        cards.ensureExists(e.cardId());
        GiftCard card = cards.findByIdForUpdate(e.cardId()).orElseThrow();

        if (e.mode() == RedemptionMode.ONLINE) {
            try {
                if (card.status() != GiftCardStatus.BLOCKED
                        && !card.leavesLeasesCovered(e.amountMinor(), leases.sumUnusedMinor(e.cardId()))) {
                    // The money is escrowed for offline stores: spending it online would break the overspend cap.
                    record(env, Outcome.DECLINED, 0, 0, FUNDS_LEASED_REASON, null);
                    return;
                }
                RedemptionOutcome out = card.redeemOnline(e.amountMinor());
                cards.save(card);
                record(env, Outcome.APPLIED, out.appliedMinor(), 0, null, null);
            } catch (InsufficientFundsException ex) {
                record(env, Outcome.DECLINED, 0, 0, "INSUFFICIENT_FUNDS", null);
            } catch (GiftCardBlockedException ex) {
                record(env, Outcome.DECLINED, 0, 0, "CARD_BLOCKED", null);
            }
            return;
        }

        // OFFLINE: the customer already left with the goods, so it is always accepted.
        // Leases bound the overspend: a store spends from its lease; a store with no lease (legacy terminal) is
        // measured against what the card pool could still have leased it. Spending beyond that is accepted (the
        // goods already left) but flagged, because only compliant terminals are covered by the hard cap.
        boolean leaseExceeded = consumeLease(card, env, e.amountMinor());
        GiftCardStatus before = card.status();
        RedemptionOutcome out = card.recordOfflineRedemption(e.amountMinor());
        cards.save(card);
        String flag = out.capExceeded() || leaseExceeded ? RedemptionOutcome.CAP_EXCEEDED_FLAG : null;
        record(env, Outcome.APPLIED, out.appliedMinor(), out.shortfallMinor(), null, flag);
        if (flag != null) {
            log.warn("ALERT policy violation {}: card {} store {} offline redemption {} (cap {}, over lease: {})", flag,
                    card.cardId(), env.storeId(), e.amountMinor(), card.offlineCapMinor(), leaseExceeded);
        }
        if (card.status() == GiftCardStatus.OVERDRAWN && before != GiftCardStatus.OVERDRAWN) {
            log.warn("ALERT gift card {} OVERDRAWN: balance {} (shortfall this redemption {})", card.cardId(),
                    card.balanceMinor(), out.shortfallMinor());
        }
    }

    /** @return true if this redemption is larger than the store's lease (or, without a lease, than the pool allows). */
    private boolean consumeLease(GiftCard card, EventEnvelope<GiftCardRedeemEvent> env, long amountMinor) {
        var existing = leases.find(card.cardId(), env.storeId());
        if (existing.isEmpty()) {
            return card.leasableMinor(amountMinor, leases.sumUnusedMinor(card.cardId())) < amountMinor;
        }
        GiftCardLease lease = existing.get();
        leases.save(lease.consume(amountMinor));
        return amountMinor > lease.remainingMinor();
    }

    private void record(EventEnvelope<GiftCardRedeemEvent> env, Outcome outcome, long applied, long shortfall,
                        String reason, String flag) {
        GiftCardRedeemEvent e = env.payload();
        redemptions.insert(new RedemptionRow(env.eventId(), e.cardId(), env.storeId(), e.amountMinor(), e.mode(),
                outcome, applied, shortfall, reason, flag, env.occurredAt()));
    }
}
