package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.StoreDayRepository;
import com.aptos.ledger.domain.StoreDayStatus;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcStoreDayRepository implements StoreDayRepository {

    private static final RowMapper<StoreDayRow> MAPPER = (rs, i) -> new StoreDayRow(
            rs.getString("store_id"), rs.getObject("business_day", LocalDate.class),
            StoreDayStatus.valueOf(rs.getString("status")), rs.getLong("total_minor"), rs.getString("close_hash"));

    private final JdbcTemplate jdbc;

    public JdbcStoreDayRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void ensureOpen(String storeId, LocalDate day) {
        jdbc.update("""
                INSERT INTO store_days (store_id, business_day, status) VALUES (?, ?, 'OPEN')
                ON CONFLICT (store_id, business_day) DO NOTHING
                """, storeId, day);
    }

    @Override
    public Optional<StoreDayRow> find(String storeId, LocalDate day) {
        return jdbc.query("SELECT * FROM store_days WHERE store_id = ? AND business_day = ?", MAPPER, storeId, day)
                .stream().findFirst();
    }

    @Override
    public Optional<StoreDayRow> findForUpdate(String storeId, LocalDate day) {
        return jdbc.query("SELECT * FROM store_days WHERE store_id = ? AND business_day = ? FOR UPDATE",
                MAPPER, storeId, day).stream().findFirst();
    }

    @Override
    public void addToTotal(String storeId, LocalDate day, long delta) {
        int n = jdbc.update("""
                UPDATE store_days SET total_minor = total_minor + ?
                WHERE store_id = ? AND business_day = ? AND status = 'OPEN'
                """, delta, storeId, day);
        if (n != 1) {
            throw new IllegalStateException("Cannot post to non-open store day " + storeId + " " + day);
        }
    }

    @Override
    public Optional<LocalDate> findEarliestOpenAfter(String storeId, LocalDate day) {
        return jdbc.query("""
                SELECT business_day FROM store_days
                WHERE store_id = ? AND status = 'OPEN' AND business_day > ?
                ORDER BY business_day LIMIT 1
                """, (rs, i) -> rs.getObject("business_day", LocalDate.class), storeId, day).stream().findFirst();
    }

    @Override
    public Optional<LocalDate> findMaxClosedDay(String storeId) {
        return jdbc.query("SELECT MAX(business_day) AS d FROM store_days WHERE store_id = ? AND status = 'CLOSED'",
                (rs, i) -> rs.getObject("d", LocalDate.class), storeId).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    @Override
    public boolean existsClosedAfter(String storeId, LocalDate day) {
        Boolean b = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM store_days WHERE store_id = ? AND status = 'CLOSED' AND business_day > ?)
                """, Boolean.class, storeId, day);
        return Boolean.TRUE.equals(b);
    }

    @Override
    public void close(String storeId, LocalDate day, Instant closedAt, String closeHash) {
        jdbc.update("""
                UPDATE store_days SET status = 'CLOSED', closed_at = ?, close_hash = ?
                WHERE store_id = ? AND business_day = ? AND status = 'OPEN'
                """, Jdbc.ts(closedAt), closeHash, storeId, day);
    }

    @Override
    public List<StoreDayRow> findByStore(String storeId) {
        return jdbc.query("SELECT * FROM store_days WHERE store_id = ? ORDER BY business_day", MAPPER, storeId);
    }

    @Override
    public List<StoreDayRow> findOpenBefore(LocalDate day, int limit) {
        return jdbc.query("""
                SELECT * FROM store_days WHERE status = 'OPEN' AND business_day < ?
                ORDER BY business_day, store_id LIMIT ?
                """, MAPPER, day, limit);
    }
}
