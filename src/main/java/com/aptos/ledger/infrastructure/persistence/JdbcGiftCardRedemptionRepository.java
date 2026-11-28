package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.GiftCardRedemptionRepository;
import com.aptos.ledger.domain.RedemptionMode;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcGiftCardRedemptionRepository implements GiftCardRedemptionRepository {

    private final JdbcTemplate jdbc;

    public JdbcGiftCardRedemptionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(RedemptionRow r) {
        jdbc.update("""
                INSERT INTO gift_card_redemptions
                  (event_id, card_id, store_id, amount_minor, mode, outcome, applied_minor, shortfall_minor, reason, flag, occurred_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, r.eventId(), r.cardId(), r.storeId(), r.amountMinor(), r.mode().name(), r.outcome().name(),
                r.appliedMinor(), r.shortfallMinor(), r.reason(), r.flag(), Jdbc.ts(r.occurredAt()));
    }

    @Override
    public List<RedemptionRow> findByCard(String cardId) {
        return jdbc.query("SELECT * FROM gift_card_redemptions WHERE card_id = ? ORDER BY occurred_at, event_id",
                (rs, i) -> new RedemptionRow(rs.getObject("event_id", UUID.class), rs.getString("card_id"),
                        rs.getString("store_id"), rs.getLong("amount_minor"), RedemptionMode.valueOf(rs.getString("mode")),
                        Outcome.valueOf(rs.getString("outcome")), rs.getLong("applied_minor"),
                        rs.getLong("shortfall_minor"), rs.getString("reason"), rs.getString("flag"),
                        Jdbc.instant(rs, "occurred_at")), cardId);
    }

    @Override
    public List<RedemptionRow> findByEventIds(Collection<UUID> eventIds) {
        if (eventIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query(con -> {
            var ps = con.prepareStatement("SELECT * FROM gift_card_redemptions WHERE event_id = ANY (?)");
            ps.setArray(1, con.createArrayOf("uuid", eventIds.toArray()));
            return ps;
        }, (rs, i) -> new RedemptionRow(rs.getObject("event_id", UUID.class), rs.getString("card_id"),
                rs.getString("store_id"), rs.getLong("amount_minor"), RedemptionMode.valueOf(rs.getString("mode")),
                Outcome.valueOf(rs.getString("outcome")), rs.getLong("applied_minor"),
                rs.getLong("shortfall_minor"), rs.getString("reason"), rs.getString("flag"),
                Jdbc.instant(rs, "occurred_at")));
    }

    @Override
    public List<RedemptionRow> findByFlag(String flag) {
        return jdbc.query("SELECT * FROM gift_card_redemptions WHERE flag = ? ORDER BY occurred_at, event_id",
                (rs, i) -> new RedemptionRow(rs.getObject("event_id", UUID.class), rs.getString("card_id"),
                        rs.getString("store_id"), rs.getLong("amount_minor"), RedemptionMode.valueOf(rs.getString("mode")),
                        Outcome.valueOf(rs.getString("outcome")), rs.getLong("applied_minor"),
                        rs.getLong("shortfall_minor"), rs.getString("reason"), rs.getString("flag"),
                        Jdbc.instant(rs, "occurred_at")), flag);
    }
}
