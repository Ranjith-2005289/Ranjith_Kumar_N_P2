package com.aptos.ledger.application.handler;

import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Factory/dispatcher. Adding an event type = adding a handler bean; nothing here changes (OCP). */
@Component
public class EventHandlerRegistry {

    private final Map<Class<?>, EventHandler<? extends PosEvent>> handlers = new HashMap<>();

    public EventHandlerRegistry(List<EventHandler<? extends PosEvent>> all) {
        for (EventHandler<? extends PosEvent> h : all) {
            if (handlers.put(h.supportedType(), h) != null) {
                throw new IllegalStateException("Duplicate handler for " + h.supportedType().getSimpleName());
            }
        }
    }

    @SuppressWarnings("unchecked")
    public void dispatch(EventEnvelope<? extends PosEvent> envelope) {
        EventHandler<PosEvent> handler = (EventHandler<PosEvent>) handlers.get(envelope.payload().getClass());
        if (handler == null) {
            throw new IllegalStateException("No handler for " + envelope.payload().getClass().getSimpleName());
        }
        handler.handle((EventEnvelope<PosEvent>) envelope);
    }

    public int size() {
        return handlers.size();
    }
}
