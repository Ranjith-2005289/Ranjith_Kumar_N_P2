package com.aptos.ledger.application.handler;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.aptos.ledger.application.port.LoyaltyRepository.LoyaltyRow;
import com.aptos.ledger.domain.LoyaltyPolicyStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/** The assessment says to "apply and log" the negative-balance policy: the log line is the audit trail. */
class LoyaltyPolicyAuditTest {

    private final LoyaltyPolicyAudit audit = new LoyaltyPolicyAudit();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(LoyaltyPolicyAudit.class);

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    private static LoyaltyRow row(long p, long n) {
        return new LoyaltyRow("c1", p, n, p - n < 0 ? LoyaltyPolicyStatus.FROZEN_NEGATIVE : LoyaltyPolicyStatus.ACTIVE);
    }

    @Test
    void crossingBelowZeroLogsAnAlert() {
        // 500 earned, burn 300 -> +200 (silent), burn 300 -> -100 (policy applied)
        audit.record(row(500, 300), 0, 300);
        assertThat(appender.list).isEmpty();
        audit.record(row(500, 600), 0, 300);
        assertThat(appender.list).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getFormattedMessage()).contains("APPLIED", "c1", "FROZEN_NEGATIVE", "-100");
        });
    }

    @Test
    void recoveringToNonNegativeLogsTheLift() {
        audit.record(row(600, 600), 100, 0);          // from -100 back to 0
        assertThat(appender.list).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.INFO);
            assertThat(e.getFormattedMessage()).contains("LIFTED", "ACTIVE");
        });
    }

    @Test
    void movesWithinTheSameSideAreNotLogged() {
        audit.record(row(100, 400), 0, 100);          // still negative
        audit.record(row(900, 100), 400, 0);          // still positive
        assertThat(appender.list).isEmpty();
    }
}
