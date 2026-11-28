package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.LoyaltyRepository;
import com.aptos.ledger.domain.LoyaltyPolicyStatus;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcLoyaltyRepository implements LoyaltyRepository {

    private final JdbcTemplate jdbc;

    public JdbcLoyaltyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public LoyaltyRow applyDelta(String customerId, long pDelta, long nDelta) {
        return jdbc.queryForObject("""
                INSERT INTO loyalty_accounts (customer_id, p_total, n_total, policy_status)
                VALUES (?, ?, ?, CASE WHEN ? - ? < 0 THEN 'FROZEN_NEGATIVE' ELSE 'ACTIVE' END)
                ON CONFLICT (customer_id) DO UPDATE SET
                    p_total = loyalty_accounts.p_total + EXCLUDED.p_total,
                    n_total = loyalty_accounts.n_total + EXCLUDED.n_total,
                    policy_status = CASE
                        WHEN (loyalty_accounts.p_total + EXCLUDED.p_total) - (loyalty_accounts.n_total + EXCLUDED.n_total) < 0
                        THEN 'FROZEN_NEGATIVE' ELSE 'ACTIVE' END,
                    updated_at = now()
                RETURNING customer_id, p_total, n_total, policy_status
                """, (rs, i) -> new LoyaltyRow(rs.getString("customer_id"), rs.getLong("p_total"), rs.getLong("n_total"),
                LoyaltyPolicyStatus.valueOf(rs.getString("policy_status"))), customerId, pDelta, nDelta, pDelta, nDelta);
    }

    @Override
    public Optional<LoyaltyRow> find(String customerId) {
        return jdbc.query("SELECT * FROM loyalty_accounts WHERE customer_id = ?",
                (rs, i) -> new LoyaltyRow(rs.getString("customer_id"), rs.getLong("p_total"), rs.getLong("n_total"),
                        LoyaltyPolicyStatus.valueOf(rs.getString("policy_status"))), customerId).stream().findFirst();
    }
}
