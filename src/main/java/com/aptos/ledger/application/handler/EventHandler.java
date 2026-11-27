package com.aptos.ledger.application.handler;

import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;

/** Strategy: one handler per event type. Handlers run inside the batch transaction. */
public interface EventHandler<T extends PosEvent> {

    Class<T> supportedType();

    void handle(EventEnvelope<T> envelope);
}
