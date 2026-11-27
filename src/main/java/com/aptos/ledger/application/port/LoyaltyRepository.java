package com.aptos.ledger.application.port;

import com.aptos.ledger.domain.LoyaltyPolicyStatus;
import java.util.Optional;

public interface LoyaltyRepository {

    record LoyaltyRow(String customerId, long pTotal, long nTotal, LoyaltyPolicyStatus policyStatus) {
        public long netBalance() { return pTotal - nTotal; }
    }

    /** Atomic commutative upsert; also recomputes policy_status in the same statement. */
    void applyDelta(String customerId, long pDelta, long nDelta);

    Optional<LoyaltyRow> find(String customerId);
}
