package com.aptos.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void addSubtractNegate() {
        Money a = Money.ofMinor(1000);
        Money b = Money.ofMinor(250);
        assertThat(a.add(b).minorUnits()).isEqualTo(1250);
        assertThat(a.subtract(b).minorUnits()).isEqualTo(750);
        assertThat(b.subtract(a).isNegative()).isTrue();
        assertThat(a.negate().minorUnits()).isEqualTo(-1000);
        assertThat(Money.ZERO.isNegative()).isFalse();
        assertThat(Money.ZERO.isZero()).isTrue();
    }

    @Test
    void valueEqualityAndOrdering() {
        assertThat(Money.ofMinor(5)).isEqualTo(Money.ofMinor(5));
        assertThat(Money.ofMinor(5)).isLessThan(Money.ofMinor(6));
    }

    @Test
    void overflowThrowsInsteadOfWrapping() {
        assertThatThrownBy(() -> Money.ofMinor(Long.MAX_VALUE).add(Money.ofMinor(1)))
                .isInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> Money.ofMinor(Long.MIN_VALUE).negate())
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void toStringFormatsMajorMinor() {
        assertThat(Money.ofMinor(2505).toString()).isEqualTo("25.05");
        assertThat(Money.ofMinor(-7).toString()).isEqualTo("-0.07");
    }
}
