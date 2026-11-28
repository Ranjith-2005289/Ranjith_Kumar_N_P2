package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.EventStoreRepository;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcEventStoreRepository implements EventStoreRepository {

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final ObjectWriter payloadWriter;

    public JdbcEventStoreRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.payloadWriter = mapper.writerFor(PosEvent.class);
    }

    @Override
    public boolean insertIfAbsent(EventEnvelope<? extends PosEvent> e) {
        String json;
        try {
            json = payloadWriter.writeValueAsString(e.payload());
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize event " + e.eventId(), ex);
        }
        int n = jdbc.update("""
                INSERT INTO event_log (event_id, batch_id, store_id, terminal_id, seq, event_type, occurred_at, payload)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                ON CONFLICT (event_id) DO NOTHING
                """,
                e.eventId(), e.batchId(), e.storeId(), e.terminalId(), e.seq(), e.eventType(),
                Jdbc.ts(e.occurredAt()), json);
        return n == 1;
    }

    private static final String BASE_SELECT = """
            SELECT event_id, batch_id, store_id, terminal_id, seq, occurred_at, payload::text AS payload FROM event_log""";

    private EventEnvelope<? extends PosEvent> mapRow(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        try {
            PosEvent payload = mapper.readValue(rs.getString("payload"), PosEvent.class);
            return new EventEnvelope<>(
                    rs.getObject("event_id", UUID.class), rs.getObject("batch_id", UUID.class),
                    rs.getString("store_id"), rs.getString("terminal_id"), rs.getLong("seq"),
                    Jdbc.instant(rs, "occurred_at"), payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Corrupt event payload " + rs.getString("event_id"), ex);
        }
    }

    @Override
    public EventPage fetchPage(long afterGlobalPos, int limit) {
        long[] last = {afterGlobalPos};
        List<EventEnvelope<? extends PosEvent>> events = jdbc.query(
                BASE_SELECT.replace("SELECT ", "SELECT global_pos, ")
                        + " WHERE global_pos > ? ORDER BY global_pos ASC LIMIT ?",
                (rs, i) -> {
                    last[0] = rs.getLong("global_pos");
                    return mapRow(rs, i);
                }, afterGlobalPos, limit);
        return new EventPage(events, last[0]);
    }

    @Override
    public long maxGlobalPos() {
        Long max = jdbc.queryForObject("SELECT COALESCE(MAX(global_pos), 0) FROM event_log", Long.class);
        return max == null ? 0 : max;
    }

    @Override
    public List<EventEnvelope<? extends PosEvent>> findForTransaction(String txnId) {
        return jdbc.query(BASE_SELECT + " WHERE payload->>'txnId' = ? OR payload->>'refTxnId' = ? ORDER BY global_pos",
                this::mapRow, txnId, txnId);
    }
}
