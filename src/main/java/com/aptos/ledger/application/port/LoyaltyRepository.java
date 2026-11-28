package com.aptos.ledger.application.port;

import com.aptos.ledger.domain.LoyaltyPolicyStatus;
import java.util.Optional;

public interface LoyaltyRepository {

    record LoyaltyRow(String customerId, long pTotal, long nTotal, LoyaltyPolicyStatus policyStatus) {}

    /** Atomic commutative upsert; also recomputes policy_status in the same statement. Returns the row after the update. */
    LoyaltyRow applyDelta(String customerId, long pDelta, long nDelta);

    Optional<LoyaltyRow> find(String customerId);
}
