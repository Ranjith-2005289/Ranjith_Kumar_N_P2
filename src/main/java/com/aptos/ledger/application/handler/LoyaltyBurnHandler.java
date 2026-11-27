package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.LoyaltyRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent.LoyaltyBurnEvent;
import org.springframework.stereotype.Component;

@Component
public class LoyaltyBurnHandler implements EventHandler<LoyaltyBurnEvent> {

    private final LoyaltyRepository loyalty;

    public LoyaltyBurnHandler(LoyaltyRepository loyalty) {
        this.loyalty = loyalty;
    }

    @Override
    public Class<LoyaltyBurnEvent> supportedType() {
        return LoyaltyBurnEvent.class;
    }

    @Override
    public void handle(EventEnvelope<LoyaltyBurnEvent> env) {
        loyalty.applyDelta(env.payload().customerId(), 0, env.payload().points());
    }
}
