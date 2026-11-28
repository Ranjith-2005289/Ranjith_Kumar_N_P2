package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.LoyaltyRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent.LoyaltyBurnEvent;
import org.springframework.stereotype.Component;

@Component
public class LoyaltyBurnHandler implements EventHandler<LoyaltyBurnEvent> {

    private final LoyaltyRepository loyalty;
    private final LoyaltyPolicyAudit audit;

    public LoyaltyBurnHandler(LoyaltyRepository loyalty, LoyaltyPolicyAudit audit) {
        this.loyalty = loyalty;
        this.audit = audit;
    }

    @Override
    public Class<LoyaltyBurnEvent> supportedType() {
        return LoyaltyBurnEvent.class;
    }

    @Override
    public void handle(EventEnvelope<LoyaltyBurnEvent> env) {
        long points = env.payload().points();
        audit.record(loyalty.applyDelta(env.payload().customerId(), 0, points), 0, points);
    }
}
