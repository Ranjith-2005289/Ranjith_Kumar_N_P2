package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.LoyaltyRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent.LoyaltyEarnEvent;
import org.springframework.stereotype.Component;

@Component
public class LoyaltyEarnHandler implements EventHandler<LoyaltyEarnEvent> {

    private final LoyaltyRepository loyalty;
    private final LoyaltyPolicyAudit audit;

    public LoyaltyEarnHandler(LoyaltyRepository loyalty, LoyaltyPolicyAudit audit) {
        this.loyalty = loyalty;
        this.audit = audit;
    }

    @Override
    public Class<LoyaltyEarnEvent> supportedType() {
        return LoyaltyEarnEvent.class;
    }

    @Override
    public void handle(EventEnvelope<LoyaltyEarnEvent> env) {
        long points = env.payload().points();
        audit.record(loyalty.applyDelta(env.payload().customerId(), points, 0), points, 0);
    }
}
