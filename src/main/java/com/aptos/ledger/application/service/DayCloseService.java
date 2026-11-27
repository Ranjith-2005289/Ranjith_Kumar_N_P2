package com.aptos.ledger.application.service;

import com.aptos.ledger.application.port.StoreDayRepository;
import com.aptos.ledger.application.port.StoreDayRepository.StoreDayRow;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent.DayCloseEvent;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Closes a (store, business day) by appending a DAY_CLOSE control event through the normal ingestion pipeline, so
 * the close sits at a fixed position in the event log and rebuilds reproduce it exactly. Idempotent: the event id
 * is derived from (store, day).
 */
@Service
public class DayCloseService {

    private final BatchIngestionService ingestion;
    private final StoreDayRepository storeDays;

    public DayCloseService(BatchIngestionService ingestion, StoreDayRepository storeDays) {
        this.ingestion = ingestion;
        this.storeDays = storeDays;
    }

    public StoreDayRow close(String storeId, LocalDate businessDay) {
        UUID eventId = UUID.nameUUIDFromBytes(("dayclose:" + storeId + ":" + businessDay).getBytes(StandardCharsets.UTF_8));
        var env = new EventEnvelope<>(eventId, UUID.randomUUID(), storeId, "SYSTEM", 0, Instant.now(),
                new DayCloseEvent(businessDay));
        ingestion.ingest(List.of(env));
        return storeDays.find(storeId, businessDay).orElseThrow();
    }
}
