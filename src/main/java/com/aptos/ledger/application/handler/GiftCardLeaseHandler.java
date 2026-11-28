package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.GiftCardLeaseRepository;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.GiftCardLease;
import com.aptos.ledger.domain.PosEvent.GiftCardLeaseEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Grants (or tops up) a store's offline lease out of the card's pool, under the card row lock. */
@Component
public class GiftCardLeaseHandler implements EventHandler<GiftCardLeaseEvent> {

    private static final Logger log = LoggerFactory.getLogger(GiftCardLeaseHandler.class);

    private final GiftCardRepository cards;
    private final GiftCardLeaseRepository leases;

    public GiftCardLeaseHandler(GiftCardRepository cards, GiftCardLeaseRepository leases) {
        this.cards = cards;
        this.leases = leases;
    }

    @Override
    public Class<GiftCardLeaseEvent> supportedType() {
        return GiftCardLeaseEvent.class;
    }

    @Override
    public void handle(EventEnvelope<GiftCardLeaseEvent> env) {
        GiftCardLeaseEvent e = env.payload();
        cards.ensureExists(e.cardId());
        GiftCard card = cards.findByIdForUpdate(e.cardId()).orElseThrow();
        long grant = card.leasableMinor(e.requestedMinor(), leases.sumUnusedMinor(e.cardId()));
        GiftCardLease lease = leases.find(e.cardId(), env.storeId())
                .orElseGet(() -> new GiftCardLease(e.cardId(), env.storeId(), 0, 0))
                .topUp(grant);
        leases.save(lease);
        // Touch the card row as well: a transaction queued behind this one on the card lock must fail with 40001 and
        // retry on a fresh snapshot, so the serialization order always equals the log (replay) order.
        cards.save(card);
        log.info("lease card={} store={} requested={} granted={} (store total {}, used {})", e.cardId(), env.storeId(),
                e.requestedMinor(), grant, lease.grantedMinor(), lease.usedMinor());
    }
}
