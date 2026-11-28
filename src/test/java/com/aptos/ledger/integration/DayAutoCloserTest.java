package com.aptos.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.aptos.ledger.application.port.DayAdjustmentRepository;
import com.aptos.ledger.application.port.StoreDayRepository;
import com.aptos.ledger.application.port.StoreDayRepository.StoreDayRow;
import com.aptos.ledger.application.service.BatchIngestionService;
import com.aptos.ledger.application.service.DayAutoCloser;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import com.aptos.ledger.domain.PosEvent.SaleEvent;
import com.aptos.ledger.domain.StoreDayStatus;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** The automatic 02:00 close: open days older than the current business day close themselves and are reported. */
class DayAutoCloserTest extends AbstractPostgresTest {

    private static final LocalDate MON = LocalDate.of(2026, 3, 9);
    private static final LocalDate TUE = MON.plusDays(1);

    @Autowired DayAutoCloser autoCloser;
    @Autowired BatchIngestionService ingestion;
    @Autowired StoreDayRepository storeDays;
    @Autowired DayAdjustmentRepository adjustments;
    @Autowired JdbcTemplate jdbc;

    private final ListAppender<ILoggingEvent> log = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(DayAutoCloser.class);
    private long seq;

    @BeforeEach
    void setUp() {
        resetDatabase(jdbc);
        seq = 0;
        log.start();
        logger.addAppender(log);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(log);
    }

    private void sale(String store, String txn, long cents, String at) {
        EventEnvelope<PosEvent> e = new EventEnvelope<>(UUID.randomUUID(), UUID.randomUUID(), store, "T1", ++seq,
                Instant.parse(at), new SaleEvent(txn, cents));
        ingestion.ingest(List.of(e));
    }

    private StoreDayRow day(String store, LocalDate d) {
        return storeDays.find(store, d).orElseThrow();
    }

    private List<String> reports() {
        return log.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith("DAY_CLOSE_REPORT")).toList();
    }

    @Test
    void openPastDayClosesAutomaticallyAndIsReportedWithStoreDayTotalAndHash() {
        sale("store-A", "T-1", 1250, "2026-03-09T10:00:00Z");
        sale("store-A", "T-2", 3000, "2026-03-10T10:00:00Z");

        int closed = autoCloser.closeDueDays(Instant.parse("2026-03-10T12:00:00Z"));   // current business day = Tue

        assertThat(closed).isEqualTo(1);
        StoreDayRow monday = day("store-A", MON);
        assertThat(monday.status()).isEqualTo(StoreDayStatus.CLOSED);
        assertThat(monday.totalMinor()).isEqualTo(1250);
        assertThat(monday.closeHash()).hasSize(64);
        assertThat(day("store-A", TUE).status()).isEqualTo(StoreDayStatus.OPEN);       // today is not closed
        assertThat(reports()).containsExactly("DAY_CLOSE_REPORT storeId=store-A businessDay=2026-03-09 totalMinor=1250 closeHash="
                + monday.closeHash());
    }

    @Test
    void theBoundaryIsTwoAmStoreLocalTime() {
        sale("store-A", "T-1", 1000, "2026-03-09T10:00:00Z");

        // 01:59:59 on Tuesday is still Monday's business day: nothing is due yet
        assertThat(autoCloser.closeDueDays(Instant.parse("2026-03-10T01:59:59Z"))).isZero();
        assertThat(day("store-A", MON).status()).isEqualTo(StoreDayStatus.OPEN);
        assertThat(reports()).isEmpty();

        // 02:00:00 starts Tuesday: Monday closes
        assertThat(autoCloser.closeDueDays(Instant.parse("2026-03-10T02:00:00Z"))).isEqualTo(1);
        assertThat(day("store-A", MON).status()).isEqualTo(StoreDayStatus.CLOSED);
    }

    @Test
    void runningTwiceIsAnIdempotentNoOpAndNeverReportsADayTwice() {
        sale("store-A", "T-1", 1000, "2026-03-09T10:00:00Z");
        Instant now = Instant.parse("2026-03-10T09:00:00Z");

        assertThat(autoCloser.closeDueDays(now)).isEqualTo(1);
        String hash = day("store-A", MON).closeHash();
        assertThat(autoCloser.closeDueDays(now)).isZero();

        assertThat(day("store-A", MON).closeHash()).isEqualTo(hash);
        assertThat(reports()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_log WHERE event_type = 'DAY_CLOSE'", Long.class))
                .isEqualTo(1L);
    }

    @Test
    void everyStoreIsClosedAndALateEventAfterTheAutoCloseBecomesAnAdjustment() {
        sale("store-A", "T-1", 1000, "2026-03-09T10:00:00Z");
        sale("store-B", "T-2", 2000, "2026-03-09T11:00:00Z");
        assertThat(autoCloser.closeDueDays(Instant.parse("2026-03-10T09:00:00Z"))).isEqualTo(2);
        assertThat(reports()).hasSize(2);

        // the Monday 21:00 $4.50 sale reaches the server on Tuesday 09:00, after Monday closed automatically
        sale("store-A", "T-LATE", 450, "2026-03-09T21:00:00Z");

        assertThat(day("store-A", MON).totalMinor()).isEqualTo(1000);                   // unchanged
        assertThat(day("store-A", TUE).totalMinor()).isEqualTo(450);                    // forward adjustment
        assertThat(adjustments.findByOriginDay("store-A", MON)).singleElement()
                .satisfies(a -> assertThat(a.deltaMinor()).isEqualTo(450));
    }

    @Test
    void nothingToCloseWhenEveryOpenDayIsTodayOrLater() {
        sale("store-A", "T-1", 1000, "2026-03-10T10:00:00Z");
        assertThat(autoCloser.closeDueDays(Instant.parse("2026-03-10T12:00:00Z"))).isZero();
        assertThat(autoCloser.closeDueDays(Instant.parse("2026-03-09T12:00:00Z"))).isZero();   // clock before the data
    }

    @Test
    void aStaleBacklogIsDrainedInOneCallInsteadOfTricklingOneDayPerTick() {
        sale("store-A", "T-1", 1000, "2026-03-01T10:00:00Z");              // nothing happened since: 8 idle days follow
        Instant now = Instant.parse("2026-03-10T09:00:00Z");

        // closing a day opens the next, so the walk Mar 1 .. Mar 9 happens inside this single call
        assertThat(autoCloser.closeDueDays(now)).isEqualTo(9);
        assertThat(autoCloser.closeDueDays(now)).isZero();                 // quiescent: no event trickles in later
        assertThat(day("store-A", LocalDate.of(2026, 3, 9)).status()).isEqualTo(StoreDayStatus.CLOSED);
        assertThat(day("store-A", LocalDate.of(2026, 3, 10)).status()).isEqualTo(StoreDayStatus.OPEN);
        assertThat(reports()).hasSize(9);
    }
}
