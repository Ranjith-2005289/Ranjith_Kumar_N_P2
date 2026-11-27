package com.aptos.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.UUID;

/** One event as a terminal would emit it. {@code seq} and {@code arrival} are assigned during workload build. */
final class SimEvent {

    enum Kind { SALE, VOID, RETURN, GC_LOAD, GC_REDEEM, LOY_EARN, LOY_BURN }

    /** BASE = ordinary terminal traffic; PROBE = atomic-batch probes; SEED/STRESS = gift-card scenario. */
    enum Stream { BASE, PROBE, SEED, STRESS }

    final UUID eventId;
    final String storeId;
    final String terminalId;
    final Instant occurredAt;
    final Kind kind;
    final String ref;          // txnId (SALE) / refTxnId (VOID, RETURN)
    final String cardId;
    final String customerId;
    final String mode;         // ONLINE | OFFLINE
    final long amount;         // minor units or loyalty points
    final Stream stream;

    long seq;
    Instant arrival;           // virtual time at which the event reaches the server
    boolean outageDelayed;

    SimEvent(UUID eventId, String storeId, String terminalId, Instant occurredAt, Kind kind, String ref,
             String cardId, String customerId, String mode, long amount, Stream stream) {
        this.eventId = eventId;
        this.storeId = storeId;
        this.terminalId = terminalId;
        this.occurredAt = occurredAt;
        this.kind = kind;
        this.ref = ref;
        this.cardId = cardId;
        this.customerId = customerId;
        this.mode = mode;
        this.amount = amount;
        this.stream = stream;
        this.arrival = occurredAt;
    }

    static SimEvent sale(UUID id, String store, String term, Instant at, String txn, long amt, Stream s) {
        return new SimEvent(id, store, term, at, Kind.SALE, txn, null, null, null, amt, s);
    }

    static SimEvent voidOf(UUID id, String store, String term, Instant at, String txn) {
        return new SimEvent(id, store, term, at, Kind.VOID, txn, null, null, null, 0, Stream.BASE);
    }

    static SimEvent returnOf(UUID id, String store, String term, Instant at, String txn, long amt) {
        return new SimEvent(id, store, term, at, Kind.RETURN, txn, null, null, null, amt, Stream.BASE);
    }

    static SimEvent giftLoad(UUID id, String store, String term, Instant at, String card, long amt) {
        return new SimEvent(id, store, term, at, Kind.GC_LOAD, null, card, null, null, amt, Stream.SEED);
    }

    static SimEvent giftRedeem(UUID id, String store, String term, Instant at, String card, long amt, String mode) {
        return new SimEvent(id, store, term, at, Kind.GC_REDEEM, null, card, null, mode, amt, Stream.STRESS);
    }

    static SimEvent loyalty(UUID id, String store, String term, Instant at, String customer, long pts, boolean earn) {
        return new SimEvent(id, store, term, at, earn ? Kind.LOY_EARN : Kind.LOY_BURN, null, null, customer, null,
                pts, Stream.BASE);
    }

    boolean isOfflineRedeem() {
        return kind == Kind.GC_REDEEM && "OFFLINE".equals(mode);
    }

    ObjectNode toJson(ObjectMapper m) {
        ObjectNode payload = m.createObjectNode();
        switch (kind) {
            case SALE -> payload.put("type", "SALE").put("txnId", ref).put("amountMinor", amount);
            case VOID -> payload.put("type", "VOID").put("refTxnId", ref);
            case RETURN -> payload.put("type", "RETURN").put("refTxnId", ref).put("amountMinor", amount);
            case GC_LOAD -> payload.put("type", "GIFT_CARD_LOAD").put("cardId", cardId).put("amountMinor", amount);
            case GC_REDEEM -> payload.put("type", "GIFT_CARD_REDEEM").put("cardId", cardId)
                    .put("amountMinor", amount).put("mode", mode);
            case LOY_EARN -> payload.put("type", "LOYALTY_EARN").put("customerId", customerId).put("points", amount);
            case LOY_BURN -> payload.put("type", "LOYALTY_BURN").put("customerId", customerId).put("points", amount);
        }
        ObjectNode e = m.createObjectNode();
        e.put("eventId", eventId.toString());
        e.put("storeId", storeId);
        e.put("terminalId", terminalId);
        e.put("seq", seq);
        e.put("occurredAt", occurredAt.toString());
        e.set("payload", payload);
        return e;
    }
}
