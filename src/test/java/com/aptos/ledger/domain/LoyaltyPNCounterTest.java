package com.aptos.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class LoyaltyPNCounterTest {

    private record Op(boolean earn, long points) {}

    private static LoyaltyPNCounter apply(List<Op> ops) {
        LoyaltyPNCounter c = new LoyaltyPNCounter();
        for (Op op : ops) {
            if (op.earn()) c.earn(op.points()); else c.burn(op.points());
        }
        return c;
    }

    @Test
    void earn500Burn300Burn300IsMinus100AndFrozen() {
        LoyaltyPNCounter c = apply(List.of(new Op(true, 500), new Op(false, 300), new Op(false, 300)));
        assertThat(c.netBalance()).isEqualTo(-100);
        assertThat(c.policyStatus()).isEqualTo(LoyaltyPolicyStatus.FROZEN_NEGATIVE);
    }

    @Test
    void everyPermutationConvergesToSameState() {
        List<Op> ops = new ArrayList<>(List.of(new Op(true, 500), new Op(false, 300), new Op(false, 300)));
        for (int i = 0; i < 20; i++) {
            Collections.shuffle(ops, new Random(i));
            LoyaltyPNCounter c = apply(ops);
            assertThat(c.pTotal()).isEqualTo(500);
            assertThat(c.nTotal()).isEqualTo(600);
            assertThat(c.netBalance()).isEqualTo(-100);
            assertThat(c.policyStatus()).isEqualTo(LoyaltyPolicyStatus.FROZEN_NEGATIVE);
        }
    }

    @Test
    void unfreezesOnceNetBalanceIsNonNegative() {
        LoyaltyPNCounter c = apply(List.of(new Op(true, 500), new Op(false, 600)));
        assertThat(c.policyStatus()).isEqualTo(LoyaltyPolicyStatus.FROZEN_NEGATIVE);
        c.earn(100);
        assertThat(c.netBalance()).isZero();
        assertThat(c.policyStatus()).isEqualTo(LoyaltyPolicyStatus.ACTIVE);
    }

    @Test
    void newCounterIsActive() {
        assertThat(new LoyaltyPNCounter().policyStatus()).isEqualTo(LoyaltyPolicyStatus.ACTIVE);
    }

    @Test
    void rejectsNonPositivePoints() {
        LoyaltyPNCounter c = new LoyaltyPNCounter();
        assertThatThrownBy(() -> c.earn(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> c.burn(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}
