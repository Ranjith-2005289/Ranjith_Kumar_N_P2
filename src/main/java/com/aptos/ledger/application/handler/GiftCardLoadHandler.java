package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.GiftCardLeaseRepository;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.PosEvent.GiftCardLoadEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class GiftCardLoadHandler implements EventHandler<GiftCardLoadEvent> {

    private static final Logger log = LoggerFactory.getLogger(GiftCardLoadHandler.class);

    private final GiftCardRepository cards;
    private final GiftCardLeaseRepository leases;

    public GiftCardLoadHandler(GiftCardRepository cards, GiftCardLeaseRepository leases) {
        this.cards = cards;
        this.leases = leases;
    }

    @Override
    public Class<GiftCardLoadEvent> supportedType() {
        return GiftCardLoadEvent.class;
    }

    @Override
    public void handle(EventEnvelope<GiftCardLoadEvent> env) {
        GiftCardLoadEvent e = env.payload();
        cards.ensureExists(e.cardId());
        GiftCard card = cards.findByIdForUpdate(e.cardId()).orElseThrow();
        card.load(e.amountMinor());
        if (e.overspendLimitMinor() != null) {
            if (leases.findByCard(e.cardId()).isEmpty()) {
                card.changeOverspendLimit(e.overspendLimitMinor());
            } else {
                // Leases were already promised out of the old pool: changing the limit now could leave them uncovered.
                log.warn("Ignoring overspendLimitMinor on load of card {}: leases already exist", e.cardId());
            }
        }
        cards.save(card);
    }
}
