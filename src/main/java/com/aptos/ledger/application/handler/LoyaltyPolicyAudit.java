package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.LoyaltyRepository.LoyaltyRow;
import com.aptos.ledger.domain.LoyaltyPNCounter;
import com.aptos.ledger.domain.LoyaltyPolicyStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Logs the negative-balance policy whenever an event moves an account across the zero line (apply on the way down,
 * lift on the way back up). The status itself is persisted atomically by the upsert; this is the audit trail.
 */
@Component
class LoyaltyPolicyAudit {

    private static final Logger log = LoggerFactory.getLogger(LoyaltyPolicyAudit.class);

    void record(LoyaltyRow after, long pDelta, long nDelta) {
        LoyaltyPNCounter now = new LoyaltyPNCounter(after.pTotal(), after.nTotal());
        LoyaltyPNCounter before = new LoyaltyPNCounter(after.pTotal() - pDelta, after.nTotal() - nDelta);
        if (before.policyStatus() == now.policyStatus()) {
            return;
        }
        if (now.policyStatus() == LoyaltyPolicyStatus.FROZEN_NEGATIVE) {
            log.warn("ALERT loyalty policy APPLIED: customer {} is FROZEN_NEGATIVE, net balance {} (offline burns exceeded earned points)",
                    after.customerId(), now.netBalance());
        } else {
            log.info("loyalty policy LIFTED: customer {} is ACTIVE again, net balance {}", after.customerId(), now.netBalance());
        }
    }
}
