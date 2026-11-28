package com.aptos.ledger.integration;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/** Singleton PostgreSQL 16 container shared by every integration test class (and Spring context). */
@SpringBootTest(properties = "ledger.auto-close.enabled=false")
public abstract class AbstractPostgresTest {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    /** event_log is append-only by trigger; the test harness (superuser) disables it just for the reset. */
    protected static void resetDatabase(JdbcTemplate jdbc) {
        jdbc.execute("ALTER TABLE event_log DISABLE TRIGGER USER");
        jdbc.execute("TRUNCATE event_log, transactions, parked_returns, store_days, day_adjustments, gift_cards, "
                + "gift_card_redemptions, loyalty_accounts, ledger_snapshots RESTART IDENTITY CASCADE");
        jdbc.execute("ALTER TABLE event_log ENABLE TRIGGER USER");
    }
}
