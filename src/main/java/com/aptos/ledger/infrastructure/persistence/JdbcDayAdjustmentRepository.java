package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.DayAdjustmentRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcDayAdjustmentRepository implements DayAdjustmentRepository {

    private static final RowMapper<DayAdjustment> MAPPER = (rs, i) -> new DayAdjustment(
            rs.getObject("adj_id", UUID.class), rs.getString("store_id"),
            rs.getObject("origin_day", LocalDate.class), rs.getObject("applied_day", LocalDate.class),
            rs.getLong("delta_minor"), rs.getString("reason"), rs.getObject("source_event_id", UUID.class));

    private final JdbcTemplate jdbc;

    public JdbcDayAdjustmentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(DayAdjustment a) {
        jdbc.update("""
                INSERT INTO day_adjustments (adj_id, store_id, origin_day, applied_day, delta_minor, reason, source_event_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, a.adjId(), a.storeId(), a.originDay(), a.appliedDay(), a.deltaMinor(), a.reason(), a.sourceEventId());
    }

    @Override
    public List<DayAdjustment> findByStore(String storeId) {
        return jdbc.query("SELECT * FROM day_adjustments WHERE store_id = ? ORDER BY origin_day, source_event_id",
                MAPPER, storeId);
    }

    @Override
    public List<DayAdjustment> findByAppliedDay(String storeId, LocalDate appliedDay) {
        return jdbc.query("SELECT * FROM day_adjustments WHERE store_id = ? AND applied_day = ? ORDER BY source_event_id",
                MAPPER, storeId, appliedDay);
    }

    @Override
    public List<DayAdjustment> findByOriginDay(String storeId, LocalDate originDay) {
        return jdbc.query("SELECT * FROM day_adjustments WHERE store_id = ? AND origin_day = ? ORDER BY source_event_id",
                MAPPER, storeId, originDay);
    }
}
