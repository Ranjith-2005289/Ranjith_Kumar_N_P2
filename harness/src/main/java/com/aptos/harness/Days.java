package com.aptos.harness;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/** Independent re-statement of the business-day rule: the day rolls over at 02:00 (UTC here). */
final class Days {
    private Days() {}

    static LocalDate businessDay(Instant occurredAt) {
        return occurredAt.atOffset(ZoneOffset.UTC).minusHours(2).toLocalDate();
    }

    /** First instant that no longer belongs to {@code day}. */
    static Instant closeInstant(LocalDate day) {
        return day.plusDays(1).atTime(2, 0).toInstant(ZoneOffset.UTC);
    }
}
