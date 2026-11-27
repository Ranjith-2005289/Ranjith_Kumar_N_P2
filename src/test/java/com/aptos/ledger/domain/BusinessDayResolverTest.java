package com.aptos.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

class BusinessDayResolverTest {

    private final BusinessDayResolver utc = BusinessDayResolver.utc();

    @Test
    void oneFiftyNineBelongsToPreviousDay() {
        assertThat(utc.resolve(Instant.parse("2026-03-10T01:59:59Z"))).isEqualTo(LocalDate.of(2026, 3, 9));
    }

    @Test
    void twoOClockStartsNewDay() {
        assertThat(utc.resolve(Instant.parse("2026-03-10T02:00:00Z"))).isEqualTo(LocalDate.of(2026, 3, 10));
    }

    @Test
    void midnightAndLateEveningBoundaries() {
        assertThat(utc.resolve(Instant.parse("2026-03-10T00:00:00Z"))).isEqualTo(LocalDate.of(2026, 3, 9));
        assertThat(utc.resolve(Instant.parse("2026-03-10T23:59:59Z"))).isEqualTo(LocalDate.of(2026, 3, 10));
    }

    @Test
    void yearBoundary() {
        assertThat(utc.resolve(Instant.parse("2026-01-01T01:00:00Z"))).isEqualTo(LocalDate.of(2025, 12, 31));
    }

    @Test
    void usesStoreTimezone() {
        BusinessDayResolver tokyo = new BusinessDayResolver(ZoneId.of("Asia/Tokyo")); // UTC+9
        // 16:59:59Z = 01:59:59 JST on Mar 11 -> still Mar 10; 17:00:00Z = 02:00 JST Mar 11 -> new day
        assertThat(tokyo.resolve(Instant.parse("2026-03-10T16:59:59Z"))).isEqualTo(LocalDate.of(2026, 3, 10));
        assertThat(tokyo.resolve(Instant.parse("2026-03-10T17:00:00Z"))).isEqualTo(LocalDate.of(2026, 3, 11));
    }

    @Test
    void closeInstantIsFirstInstantOfNextBusinessDay() {
        LocalDate day = LocalDate.of(2026, 3, 9);
        Instant close = utc.closeInstant(day);
        assertThat(close).isEqualTo(Instant.parse("2026-03-10T02:00:00Z"));
        assertThat(utc.resolve(close.minusSeconds(1))).isEqualTo(day);
        assertThat(utc.resolve(close)).isEqualTo(day.plusDays(1));
    }
}
