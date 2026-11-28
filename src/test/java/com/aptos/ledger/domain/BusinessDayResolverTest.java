package com.aptos.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class BusinessDayResolverTest {

    private final BusinessDayResolver utc = new BusinessDayResolver(ZoneOffset.UTC);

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
    void dstTransitionsKeepWallClockTwoAmBoundary() {
        BusinessDayResolver ny = new BusinessDayResolver(ZoneId.of("America/New_York"));
        // spring forward 2026-03-08: 02:00 EST -> 03:00 EDT. 06:59:59Z = 01:59:59 EST (prev day); 07:00Z = 03:00 EDT
        assertThat(ny.resolve(Instant.parse("2026-03-08T06:59:59Z"))).isEqualTo(LocalDate.of(2026, 3, 7));
        assertThat(ny.resolve(Instant.parse("2026-03-08T07:00:00Z"))).isEqualTo(LocalDate.of(2026, 3, 8));
        // fall back 2026-11-01: 01:30 happens twice (05:30Z EDT and 06:30Z EST), both still the previous day
        assertThat(ny.resolve(Instant.parse("2026-11-01T05:30:00Z"))).isEqualTo(LocalDate.of(2026, 10, 31));
        assertThat(ny.resolve(Instant.parse("2026-11-01T06:30:00Z"))).isEqualTo(LocalDate.of(2026, 10, 31));
        assertThat(ny.resolve(Instant.parse("2026-11-01T07:00:00Z"))).isEqualTo(LocalDate.of(2026, 11, 1));
    }
}
