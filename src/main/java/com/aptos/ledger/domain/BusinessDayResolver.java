package com.aptos.ledger.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * Maps an instant to its business day. The day rolls over at 02:00 store-local wall-clock time:
 * 00:00:00–01:59:59 belongs to the previous calendar day; 02:00:00 starts the new one.
 */
public final class BusinessDayResolver {

    public static final LocalTime CLOSE_TIME = LocalTime.of(2, 0);

    private final ZoneId zone;

    public BusinessDayResolver(ZoneId zone) {
        this.zone = java.util.Objects.requireNonNull(zone, "zone");
    }

    public LocalDate resolve(Instant occurredAt) {
        return occurredAt.atZone(zone).toLocalDateTime()
                .minusHours(CLOSE_TIME.getHour())
                .minusMinutes(CLOSE_TIME.getMinute())
                .toLocalDate();
    }
}
