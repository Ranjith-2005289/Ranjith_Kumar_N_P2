package com.aptos.ledger.application.port;

import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import java.util.List;

public interface EventStoreRepository {

    /** @return true if newly inserted; false if the event_id already existed (caller must skip all side effects). */
    boolean insertIfAbsent(EventEnvelope<? extends PosEvent> envelope);

    /** Events with {@code global_pos > afterGlobalPos}, strictly ascending: the deterministic replay order. */
    List<EventEnvelope<? extends PosEvent>> fetchAllOrderedByGlobalPos(long afterGlobalPos);

    long maxGlobalPos();

    long count();

    /** Events that created or referenced this transaction id (SALE txnId / VOID,RETURN refTxnId), in log order. */
    List<EventEnvelope<? extends PosEvent>> findForTransaction(String txnId);
}
