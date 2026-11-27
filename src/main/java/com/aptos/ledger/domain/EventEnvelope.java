package com.aptos.ledger.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** A {@link PosEvent} plus the transport metadata the ledger needs for idempotency and ordering. */
public record EventEnvelope<T extends PosEvent>(
        UUID eventId,
        UUID batchId,
        String storeId,
        String terminalId,
        long seq,
        Instant occurredAt,
        T payload) {

    public EventEnvelope {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(storeId, "storeId");
        Objects.requireNonNull(terminalId, "terminalId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(payload, "payload");
    }

    public String eventType() {
        return payload.eventType();
    }
}
