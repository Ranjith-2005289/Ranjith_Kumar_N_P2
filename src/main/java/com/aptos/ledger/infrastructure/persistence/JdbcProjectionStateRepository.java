package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.ProjectionStateRepository;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcProjectionStateRepository implements ProjectionStateRepository {

    /** Parents before children (FK order) for restore. */
    private static final List<String> TABLES = List.of(
            "gift_cards", "gift_card_leases", "gift_card_redemptions", "transactions", "parked_returns",
            "store_days", "day_adjustments", "loyalty_accounts");

    /** Canonical, timestamp-free projections; each ordered by primary key. */
    private static final List<String> CANONICAL_SQL = List.of(
            "SELECT 'SD|'||store_id||'|'||business_day||'|'||status||'|'||total_minor||'|'||COALESCE(close_hash,'') FROM store_days ORDER BY store_id, business_day",
            "SELECT 'DA|'||adj_id||'|'||store_id||'|'||origin_day||'|'||applied_day||'|'||delta_minor||'|'||reason||'|'||source_event_id FROM day_adjustments ORDER BY adj_id",
            "SELECT 'TX|'||txn_id||'|'||store_id||'|'||business_day||'|'||amount_minor||'|'||status||'|'||source_event_id FROM transactions ORDER BY txn_id",
            "SELECT 'PR|'||event_id||'|'||ref_txn_id||'|'||kind||'|'||amount_minor||'|'||(resolved_at IS NOT NULL) FROM parked_returns ORDER BY event_id",
            "SELECT 'GC|'||card_id||'|'||balance_minor||'|'||offline_spent_minor||'|'||status||'|'||overspend_limit_minor FROM gift_cards ORDER BY card_id",
            "SELECT 'GL|'||card_id||'|'||store_id||'|'||granted_minor||'|'||used_minor FROM gift_card_leases ORDER BY card_id, store_id",
            "SELECT 'LA|'||customer_id||'|'||p_total||'|'||n_total||'|'||policy_status FROM loyalty_accounts ORDER BY customer_id");

    private final JdbcTemplate jdbc;

    public JdbcProjectionStateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void truncateAll() {
        jdbc.execute("TRUNCATE " + String.join(", ", TABLES));
    }

    @Override
    public String exportStateJson() {
        StringBuilder sql = new StringBuilder("SELECT jsonb_build_object(");
        for (int i = 0; i < TABLES.size(); i++) {
            String t = TABLES.get(i);
            if (i > 0) sql.append(", ");
            sql.append('\'').append(t).append("', (SELECT COALESCE(jsonb_agg(to_jsonb(x)), '[]'::jsonb) FROM ")
               .append(t).append(" x)");
        }
        sql.append(")::text");
        return jdbc.queryForObject(sql.toString(), String.class);
    }

    @Override
    public void restoreState(String stateJson) {
        for (String t : TABLES) {
            jdbc.update("INSERT INTO " + t + " SELECT * FROM jsonb_populate_recordset(NULL::" + t + ", (?::jsonb) -> '" + t + "')",
                    stateJson);
        }
    }

    @Override
    public List<String> canonicalLines() {
        List<String> lines = new ArrayList<>();
        for (String sql : CANONICAL_SQL) {
            lines.addAll(jdbc.queryForList(sql, String.class));
        }
        return lines;
    }
}
