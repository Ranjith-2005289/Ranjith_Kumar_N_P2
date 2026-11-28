package com.aptos.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Order independence of the merged balance is proven end-to-end through the real upsert in the integration tests. */
class LoyaltyPNCounterTest {

    @Test
    void earn500BurnTwice300IsMinus100AndFrozen() {
        LoyaltyPNCounter c = new LoyaltyPNCounter(500, 600);
        assertThat(c.netBalance()).isEqualTo(-100);
        assertThat(c.policyStatus()).isEqualTo(LoyaltyPolicyStatus.FROZEN_NEGATIVE);
    }

    @Test
    void zeroAndPositiveNetBalancesAreActive() {
        assertThat(new LoyaltyPNCounter(0, 0).policyStatus()).isEqualTo(LoyaltyPolicyStatus.ACTIVE);
        assertThat(new LoyaltyPNCounter(600, 600).policyStatus()).isEqualTo(LoyaltyPolicyStatus.ACTIVE);
        assertThat(new LoyaltyPNCounter(700, 600).netBalance()).isEqualTo(100);
    }

    @Test
    void policyBoundaryIsExactlyZero() {
        assertThat(new LoyaltyPNCounter(100, 101).policyStatus()).isEqualTo(LoyaltyPolicyStatus.FROZEN_NEGATIVE);
        assertThat(new LoyaltyPNCounter(100, 100).policyStatus()).isEqualTo(LoyaltyPolicyStatus.ACTIVE);
    }

    @Test
    void totalsAreMonotonicCounters() {
        assertThatThrownBy(() -> new LoyaltyPNCounter(-1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LoyaltyPNCounter(0, -1)).isInstanceOf(IllegalArgumentException.class);
    }
}
