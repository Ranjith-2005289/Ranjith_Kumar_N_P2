package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.PosEvent.GiftCardLoadEvent;
import org.springframework.stereotype.Component;

@Component
public class GiftCardLoadHandler implements EventHandler<GiftCardLoadEvent> {

    private final GiftCardRepository cards;

    public GiftCardLoadHandler(GiftCardRepository cards) {
        this.cards = cards;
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
        cards.save(card);
    }
}
