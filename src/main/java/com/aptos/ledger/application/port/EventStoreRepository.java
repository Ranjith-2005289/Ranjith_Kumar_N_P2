package com.aptos.ledger.application.port;

import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import java.util.List;

public interface EventStoreRepository {

    /** @return true if newly inserted; false if the event_id already existed (caller must skip all side effects). */
    boolean insertIfAbsent(EventEnvelope<? extends PosEvent> envelope);

    /** One keyset page; {@code lastGlobalPos} is the cursor for the next call (unchanged input when the page is empty). */
    record EventPage(List<EventEnvelope<? extends PosEvent>> events, long lastGlobalPos) {}

    /**
     * At most {@code limit} events with {@code global_pos > afterGlobalPos}, strictly ascending: the deterministic
     * replay order, read as {@code WHERE global_pos > :cursor ORDER BY global_pos LIMIT :n} so memory stays O(page).
     */
    EventPage fetchPage(long afterGlobalPos, int limit);

    long maxGlobalPos();

    /** Events that created or referenced this transaction id (SALE txnId / VOID,RETURN refTxnId), in log order. */
    List<EventEnvelope<? extends PosEvent>> findForTransaction(String txnId);
}
