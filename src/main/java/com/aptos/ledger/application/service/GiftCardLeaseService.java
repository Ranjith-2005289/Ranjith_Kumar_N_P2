package com.aptos.ledger.application.service;

import com.aptos.ledger.application.port.GiftCardLeaseRepository;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.GiftCardLease;
import com.aptos.ledger.domain.PosEvent.GiftCardLeaseEvent;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Store balance leases (escrow). A store asks for an offline spending allowance on a card while it is still online;
 * the request is appended to the event log like any other event, so the grant is replayed identically on rebuild and
 * a retried request (same {@code requestId}) is a no-op.
 */
@Service
public class GiftCardLeaseService {

    /** {@code leaseGrantedMinor}/{@code leaseUsedMinor} are the store's totals on the card, not just this call's grant. */
    public record LeaseView(String cardId, String storeId, long requestedMinor, long leaseGrantedMinor,
                            long leaseUsedMinor, long balanceMinor, long overspendLimitMinor) {}

    private final BatchIngestionService ingestion;
    private final GiftCardRepository cards;
    private final GiftCardLeaseRepository leases;

    public GiftCardLeaseService(BatchIngestionService ingestion, GiftCardRepository cards,
                                GiftCardLeaseRepository leases) {
        this.ingestion = ingestion;
        this.cards = cards;
        this.leases = leases;
    }

    public LeaseView requestLease(String cardId, String storeId, long requestedMinor, UUID requestId) {
        UUID eventId = requestId != null ? requestId : UUID.randomUUID();
        var env = new EventEnvelope<>(eventId, UUID.randomUUID(), storeId, "LEASE-API", 0, Instant.now(),
                new GiftCardLeaseEvent(cardId, requestedMinor));
        ingestion.ingest(List.of(env));
        GiftCard card = cards.findById(cardId).orElseThrow();
        GiftCardLease lease = leases.find(cardId, storeId).orElseThrow();
        return new LeaseView(cardId, storeId, requestedMinor, lease.grantedMinor(), lease.usedMinor(),
                card.balanceMinor(), card.overspendLimitMinor());
    }
}
