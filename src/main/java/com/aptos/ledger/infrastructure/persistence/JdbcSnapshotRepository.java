package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.SnapshotRepository;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcSnapshotRepository implements SnapshotRepository {

    private final JdbcTemplate jdbc;

    public JdbcSnapshotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void save(Snapshot s) {
        jdbc.update("""
                INSERT INTO ledger_snapshots (snapshot_id, as_of_global_pos, state_hash, state, created_at)
                VALUES (?, ?, ?, ?::jsonb, ?)
                """, s.snapshotId(), s.asOfGlobalPos(), s.stateHash(), s.stateJson(), Jdbc.ts(s.createdAt()));
    }

    @Override
    public Optional<Snapshot> findLatest() {
        return jdbc.query("""
                SELECT snapshot_id, as_of_global_pos, state_hash, state::text AS state, created_at
                FROM ledger_snapshots ORDER BY as_of_global_pos DESC, created_at DESC LIMIT 1
                """, (rs, i) -> new Snapshot(rs.getObject("snapshot_id", UUID.class), rs.getLong("as_of_global_pos"),
                rs.getString("state_hash"), rs.getString("state"), Jdbc.instant(rs, "created_at"))).stream().findFirst();
    }
}
