package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.GiftCardLeaseRepository;
import com.aptos.ledger.domain.GiftCardLease;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcGiftCardLeaseRepository implements GiftCardLeaseRepository {

    private static final RowMapper<GiftCardLease> MAPPER = (rs, i) -> new GiftCardLease(
            rs.getString("card_id"), rs.getString("store_id"), rs.getLong("granted_minor"), rs.getLong("used_minor"));

    private final JdbcTemplate jdbc;

    public JdbcGiftCardLeaseRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<GiftCardLease> find(String cardId, String storeId) {
        return jdbc.query("SELECT * FROM gift_card_leases WHERE card_id = ? AND store_id = ?", MAPPER, cardId, storeId)
                .stream().findFirst();
    }

    @Override
    public void save(GiftCardLease l) {
        jdbc.update("""
                INSERT INTO gift_card_leases (card_id, store_id, granted_minor, used_minor) VALUES (?, ?, ?, ?)
                ON CONFLICT (card_id, store_id) DO UPDATE
                SET granted_minor = EXCLUDED.granted_minor, used_minor = EXCLUDED.used_minor
                """, l.cardId(), l.storeId(), l.grantedMinor(), l.usedMinor());
    }

    @Override
    public long sumUnusedMinor(String cardId) {
        Long sum = jdbc.queryForObject(
                "SELECT COALESCE(SUM(granted_minor - used_minor), 0) FROM gift_card_leases WHERE card_id = ?",
                Long.class, cardId);
        return sum == null ? 0 : sum;
    }

    @Override
    public List<GiftCardLease> findByCard(String cardId) {
        return jdbc.query("SELECT * FROM gift_card_leases WHERE card_id = ? ORDER BY store_id", MAPPER, cardId);
    }
}
