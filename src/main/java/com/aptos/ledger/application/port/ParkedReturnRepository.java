package com.aptos.ledger.application.port;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface ParkedReturnRepository {

    enum Kind { VOID, RETURN }

    record ParkedRow(UUID eventId, String refTxnId, String storeId, Kind kind, long amountMinor, Instant occurredAt) {}

    void park(ParkedRow row);

    /** Unresolved rows for a transaction, ordered by (occurred_at, event_id) for determinism. */
    List<ParkedRow> findUnresolvedByRefTxn(String refTxnId);

    void markResolved(UUID eventId);

    long countUnresolved();

    boolean existsByEventId(UUID eventId);

    /** All unresolved parked rows (operator exception report). */
    List<ParkedRow> findAllUnresolved();
}
