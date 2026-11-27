package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.LoyaltyRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent.LoyaltyEarnEvent;
import org.springframework.stereotype.Component;

@Component
public class LoyaltyEarnHandler implements EventHandler<LoyaltyEarnEvent> {

    private final LoyaltyRepository loyalty;

    public LoyaltyEarnHandler(LoyaltyRepository loyalty) {
        this.loyalty = loyalty;
    }

    @Override
    public Class<LoyaltyEarnEvent> supportedType() {
        return LoyaltyEarnEvent.class;
    }

    @Override
    public void handle(EventEnvelope<LoyaltyEarnEvent> env) {
        loyalty.applyDelta(env.payload().customerId(), env.payload().points(), 0);
    }
}
