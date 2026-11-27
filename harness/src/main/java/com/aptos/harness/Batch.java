package com.aptos.harness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A terminal flush. {@code lane} = store id: batches of one store are sent in virtual-time order by a single thread
 * (they all post to that store's hot day rows); {@code null} lane = free pool (gift-card race batches).
 */
record Batch(UUID batchId, String lane, List<SimEvent> events, Instant virtualTime, boolean barrierBefore,
             String label) {

    String toJson(ObjectMapper m) {
        ObjectNode root = m.createObjectNode();
        root.put("batchId", batchId.toString());
        ArrayNode arr = root.putArray("events");
        events.forEach(e -> arr.add(e.toJson(m)));
        return root.toString();
    }
}
