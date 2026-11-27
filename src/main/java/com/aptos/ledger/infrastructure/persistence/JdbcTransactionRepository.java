package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.TransactionRepository;
import com.aptos.ledger.domain.TransactionStatus;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcTransactionRepository implements TransactionRepository {

    private static final RowMapper<TxnRow> MAPPER = (rs, i) -> new TxnRow(
            rs.getString("txn_id"), rs.getString("store_id"), rs.getObject("business_day", LocalDate.class),
            rs.getLong("amount_minor"), TransactionStatus.valueOf(rs.getString("status")),
            rs.getObject("source_event_id", UUID.class));

    private final JdbcTemplate jdbc;

    public JdbcTransactionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(TxnRow r) {
        jdbc.update("""
                INSERT INTO transactions (txn_id, store_id, business_day, amount_minor, status, source_event_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, r.txnId(), r.storeId(), r.businessDay(), r.amountMinor(), r.status().name(), r.sourceEventId());
    }

    @Override
    public Optional<TxnRow> findById(String txnId) {
        return jdbc.query("SELECT * FROM transactions WHERE txn_id = ?", MAPPER, txnId).stream().findFirst();
    }

    @Override
    public void updateStatus(String txnId, TransactionStatus status) {
        jdbc.update("UPDATE transactions SET status = ? WHERE txn_id = ?", status.name(), txnId);
    }

    @Override
    public List<TxnRow> findByStoreAndDay(String storeId, LocalDate businessDay) {
        return jdbc.query("SELECT * FROM transactions WHERE store_id = ? AND business_day = ? ORDER BY txn_id",
                MAPPER, storeId, businessDay);
    }
}
