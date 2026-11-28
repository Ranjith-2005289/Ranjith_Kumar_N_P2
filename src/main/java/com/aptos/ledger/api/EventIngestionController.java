package com.aptos.ledger.api;

import com.aptos.ledger.application.service.BatchIngestionService;
import com.aptos.ledger.application.service.BatchResult;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import jakarta.validation.Valid;
import java.util.ArrayList;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Write side: event batch ingestion only. */
@RestController
@RequestMapping("/api/v1/events")
public class EventIngestionController {

    private final BatchIngestionService ingestion;
    private final InstanceIdFilter instance;

    public EventIngestionController(BatchIngestionService ingestion, InstanceIdFilter instance) {
        this.ingestion = ingestion;
        this.instance = instance;
    }

    @PostMapping("/batch")
    public BatchResponse ingest(@Valid @RequestBody IngestBatchRequest request) {
        List<EventEnvelope<? extends PosEvent>> envelopes = new ArrayList<>();
        for (IngestBatchRequest.EventDto e : request.events()) {
            if (e.payload() instanceof PosEvent.DayCloseEvent) {
                throw new InvalidRequestException(
                        "DAY_CLOSE is an internal control event; use POST /api/v1/stores/{storeId}/days/{day}/close");
            }
            if (e.payload() instanceof PosEvent.GiftCardLeaseEvent) {
                throw new InvalidRequestException(
                        "GIFT_CARD_LEASE is an internal control event; use POST /api/v1/gift-cards/{cardId}/leases");
            }
            envelopes.add(new EventEnvelope<>(e.eventId(), request.batchId(), e.storeId(), e.terminalId(),
                    e.seq(), e.occurredAt(), e.payload()));
        }
        BatchResult r = ingestion.ingest(envelopes);
        return new BatchResponse(request.batchId(), r.applied(), r.duplicates(), r.parked(), instance.instanceId(),
                r.redemptionOutcomes().isEmpty() ? null : r.redemptionOutcomes());
    }
}
