package com.aptos.ledger.infrastructure.persistence;

import com.aptos.ledger.application.port.LedgerLockRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcLedgerLockRepository implements LedgerLockRepository {

    private static final long LEDGER_LOCK_KEY = 0x504F5300L;

    private final JdbcTemplate jdbc;

    public JdbcLedgerLockRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void lockShared() {
        jdbc.queryForList("SELECT pg_advisory_xact_lock_shared(?)", LEDGER_LOCK_KEY);
    }

    @Override
    public void lockExclusive() {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(?)", LEDGER_LOCK_KEY);
    }
}
