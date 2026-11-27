package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.ParkedReturnRepository;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcParkedReturnRepository implements ParkedReturnRepository {

    private final JdbcTemplate jdbc;

    public JdbcParkedReturnRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void park(ParkedRow r) {
        jdbc.update("""
                INSERT INTO parked_returns (event_id, ref_txn_id, store_id, kind, amount_minor, occurred_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, r.eventId(), r.refTxnId(), r.storeId(), r.kind().name(), r.amountMinor(), Jdbc.ts(r.occurredAt()));
    }

    @Override
    public List<ParkedRow> findUnresolvedByRefTxn(String refTxnId) {
        return jdbc.query("""
                SELECT event_id, ref_txn_id, store_id, kind, amount_minor, occurred_at
                FROM parked_returns WHERE ref_txn_id = ? AND resolved_at IS NULL
                ORDER BY occurred_at, event_id
                """, (rs, i) -> new ParkedRow(rs.getObject("event_id", UUID.class), rs.getString("ref_txn_id"),
                rs.getString("store_id"), Kind.valueOf(rs.getString("kind")), rs.getLong("amount_minor"),
                Jdbc.instant(rs, "occurred_at")), refTxnId);
    }

    @Override
    public void markResolved(UUID eventId) {
        jdbc.update("UPDATE parked_returns SET resolved_at = now() WHERE event_id = ?", eventId);
    }

    @Override
    public long countUnresolved() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM parked_returns WHERE resolved_at IS NULL", Long.class);
        return n == null ? 0 : n;
    }

    @Override
    public boolean existsByEventId(UUID eventId) {
        Boolean b = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM parked_returns WHERE event_id = ?)", Boolean.class, eventId);
        return Boolean.TRUE.equals(b);
    }

    @Override
    public List<ParkedRow> findAllUnresolved() {
        return jdbc.query("""
                SELECT event_id, ref_txn_id, store_id, kind, amount_minor, occurred_at
                FROM parked_returns WHERE resolved_at IS NULL ORDER BY occurred_at, event_id
                """, (rs, i) -> new ParkedRow(rs.getObject("event_id", UUID.class), rs.getString("ref_txn_id"),
                rs.getString("store_id"), Kind.valueOf(rs.getString("kind")), rs.getLong("amount_minor"),
                Jdbc.instant(rs, "occurred_at")));
    }
}
