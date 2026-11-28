package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.GiftCardStatus;
import java.sql.Array;
import java.util.Collection;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcGiftCardRepository implements GiftCardRepository {

    private static final RowMapper<GiftCard> MAPPER = (rs, i) -> new GiftCard(
            rs.getString("card_id"), rs.getLong("balance_minor"), rs.getLong("offline_cap_minor"),
            rs.getLong("offline_spent_minor"), GiftCardStatus.valueOf(rs.getString("status")),
            rs.getLong("overspend_limit_minor"));

    private final JdbcTemplate jdbc;

    public JdbcGiftCardRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void ensureExists(String cardId) {
        jdbc.update("INSERT INTO gift_cards (card_id, balance_minor) VALUES (?, 0) ON CONFLICT (card_id) DO NOTHING",
                cardId);
    }

    @Override
    public Optional<GiftCard> findByIdForUpdate(String cardId) {
        return jdbc.query("SELECT * FROM gift_cards WHERE card_id = ? FOR UPDATE", MAPPER, cardId).stream().findFirst();
    }

    @Override
    public Optional<GiftCard> findById(String cardId) {
        return jdbc.query("SELECT * FROM gift_cards WHERE card_id = ?", MAPPER, cardId).stream().findFirst();
    }

    @Override
    public void lockAllForUpdate(Collection<String> sortedCardIds) {
        if (sortedCardIds.isEmpty()) {
            return;
        }
        jdbc.query(con -> {
            var ps = con.prepareStatement(
                    "SELECT card_id FROM gift_cards WHERE card_id = ANY (?) ORDER BY card_id FOR UPDATE");
            Array arr = con.createArrayOf("varchar", sortedCardIds.toArray());
            ps.setArray(1, arr);
            return ps;
        }, rs -> { /* rows are locked as they stream through, in ORDER BY order */ });
    }

    @Override
    public void save(GiftCard c) {
        jdbc.update("""
                UPDATE gift_cards SET balance_minor = ?, offline_spent_minor = ?, status = ?, version = version + 1
                WHERE card_id = ?
                """, c.balanceMinor(), c.offlineSpentMinor(), c.status().name(), c.cardId());
    }

    @Override
    public java.util.List<GiftCard> findByStatus(GiftCardStatus status) {
        return jdbc.query("SELECT * FROM gift_cards WHERE status = ? ORDER BY card_id", MAPPER, status.name());
    }
}
