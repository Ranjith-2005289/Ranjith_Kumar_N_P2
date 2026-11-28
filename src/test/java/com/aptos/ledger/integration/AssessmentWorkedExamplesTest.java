package com.aptos.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.aptos.ledger.application.port.DayAdjustmentRepository;
import com.aptos.ledger.application.port.DayAdjustmentRepository.DayAdjustment;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.Outcome;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.RedemptionRow;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.application.port.LoyaltyRepository;
import com.aptos.ledger.application.port.StoreDayRepository;
import com.aptos.ledger.application.port.StoreDayRepository.StoreDayRow;
import com.aptos.ledger.application.port.TransactionRepository;
import com.aptos.ledger.application.service.BatchIngestionService;
import com.aptos.ledger.application.service.BatchResult;
import com.aptos.ledger.application.service.DayCloseService;
import com.aptos.ledger.application.service.LedgerQueryService;
import com.aptos.ledger.application.service.RebuildResult;
import com.aptos.ledger.application.service.RebuildService;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.GiftCardStatus;
import com.aptos.ledger.domain.LoyaltyPolicyStatus;
import com.aptos.ledger.domain.PosEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardLoadEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardRedeemEvent;
import com.aptos.ledger.domain.PosEvent.LoyaltyBurnEvent;
import com.aptos.ledger.domain.PosEvent.LoyaltyEarnEvent;
import com.aptos.ledger.domain.PosEvent.ReturnEvent;
import com.aptos.ledger.domain.PosEvent.SaleEvent;
import com.aptos.ledger.domain.PosEvent.VoidEvent;
import com.aptos.ledger.domain.RedemptionMode;
import com.aptos.ledger.domain.StoreDayStatus;
import com.aptos.ledger.domain.TransactionStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The "Worked examples" table on page 6 of the Problem 2 assessment, reproduced verbatim (same ids, amounts and
 * arrival order) against real PostgreSQL. The standalone harness asserts the same eight cases against the live stack.
 */
class AssessmentWorkedExamplesTest extends AbstractPostgresTest {

    private static final String STORE_12 = "store-12";
    private static final LocalDate MONDAY = LocalDate.of(2026, 3, 9);
    private static final LocalDate TUESDAY = MONDAY.plusDays(1);

    @Autowired BatchIngestionService ingestion;
    @Autowired DayCloseService dayClose;
    @Autowired RebuildService rebuild;
    @Autowired LedgerQueryService queries;
    @Autowired TransactionRepository transactions;
    @Autowired StoreDayRepository storeDays;
    @Autowired DayAdjustmentRepository adjustments;
    @Autowired GiftCardRepository giftCards;
    @Autowired GiftCardRedemptionRepository redemptions;
    @Autowired LoyaltyRepository loyalty;
    @Autowired JdbcTemplate jdbc;

    private long seq;
    private final ListAppender<ILoggingEvent> policyLog = new ListAppender<>();
    private final Logger policyLogger =
            (Logger) LoggerFactory.getLogger("com.aptos.ledger.application.handler.LoyaltyPolicyAudit");

    @BeforeEach
    void reset() {
        resetDatabase(jdbc);
        seq = 0;
        policyLog.start();
        policyLogger.addAppender(policyLog);
    }

    @AfterEach
    void detach() {
        policyLogger.detachAppender(policyLog);
    }

    // ------------------------------------------------------------------ helpers

    private <T extends PosEvent> EventEnvelope<T> event(String store, String terminal, Instant at, T payload) {
        return new EventEnvelope<>(UUID.randomUUID(), UUID.randomUUID(), store, terminal, ++seq, at, payload);
    }

    @SafeVarargs
    private final BatchResult upload(EventEnvelope<? extends PosEvent>... events) {
        return ingestion.ingest(List.of(events));
    }

    private long total(String store, LocalDate day) {
        return storeDays.find(store, day).map(StoreDayRow::totalMinor).orElse(0L);
    }

    private long eventLogRows() {
        return jdbc.queryForObject("SELECT count(*) FROM event_log", Long.class);
    }

    /** SHA-256 over the totals table (store_days), rows in primary-key order, timestamps excluded. */
    private String totalsTableSha256() throws Exception {
        List<String> rows = jdbc.queryForList("""
                SELECT store_id || '|' || business_day || '|' || status || '|' || total_minor || '|' || COALESCE(close_hash, '')
                FROM store_days ORDER BY store_id, business_day""", String.class);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(String.join("\n", rows).getBytes(StandardCharsets.UTF_8)));
    }

    // ------------------------------------------------------------------ page 6, row by row

    /** Duplicate event: sale e-101 ($12.50) arrives three times from the same terminal -> +1,250, not +3,750. */
    @Test
    void duplicateEvent_e101_arrivesThreeTimes_countedOnce() {
        var e101 = event(STORE_12, "term-1", Instant.parse("2026-03-09T12:00:00Z"), new SaleEvent("s-101", 1250));

        BatchResult first = upload(e101);
        BatchResult second = upload(e101);
        BatchResult third = upload(e101);

        assertThat(List.of(first.applied(), second.applied(), third.applied())).containsExactly(1, 0, 0);
        assertThat(List.of(first.duplicates(), second.duplicates(), third.duplicates())).containsExactly(0, 1, 1);
        assertThat(total(STORE_12, MONDAY)).isEqualTo(1250).isNotEqualTo(3750);
        assertThat(eventLogRows()).isEqualTo(1);
    }

    /** Out of order: void v-7 (cancelling sale s-40) uploaded before s-40 -> s-40 voided, contributes 0. */
    @Test
    void outOfOrder_voidV7UploadedBeforeSaleS40_saleVoidedAndContributesZero() {
        upload(event(STORE_12, "term-1", Instant.parse("2026-03-09T12:25:00Z"), new VoidEvent("s-40")));
        upload(event(STORE_12, "term-1", Instant.parse("2026-03-09T12:20:00Z"), new SaleEvent("s-40", 3000)));

        assertThat(transactions.findById("s-40").orElseThrow().status()).isEqualTo(TransactionStatus.VOIDED);
        assertThat(total(STORE_12, MONDAY)).isZero();
    }

    /** Orphan return: r-9 for s-55 arrives at 10:00, s-55 at 11:30 -> parked at 10:00, both applied at 11:30. */
    @Test
    void orphanReturn_r9ArrivesBeforeSaleS55_parkedThenBothApplied() {
        upload(event(STORE_12, "term-1", Instant.parse("2026-03-09T10:00:00Z"), new ReturnEvent("s-55", 500)));   // 10:00
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parked_returns WHERE resolved_at IS NULL", Long.class))
                .isEqualTo(1);
        assertThat(transactions.findById("s-55")).isEmpty();

        upload(event(STORE_12, "term-2", Instant.parse("2026-03-09T09:30:00Z"), new SaleEvent("s-55", 2000)));   // 11:30

        assertThat(jdbc.queryForObject("SELECT count(*) FROM parked_returns WHERE resolved_at IS NULL", Long.class)).isZero();
        assertThat(transactions.findById("s-55").orElseThrow().status()).isEqualTo(TransactionStatus.RETURNED);
        assertThat(total(STORE_12, MONDAY)).isEqualTo(1500);                        // 2000 sale - 500 return
    }

    /**
     * Day close: store 12's Monday closes at 02:00 Tuesday. A Monday 21:00 sale of $4.50 arrives Tuesday 09:00:
     * Monday's stored total does not change; book +450 on Tuesday, linked to Monday.
     */
    @Test
    void dayClose_mondayLateSaleOf450_adjustmentOnTuesdayLinkedToMonday() {
        upload(event(STORE_12, "term-1", Instant.parse("2026-03-09T10:00:00Z"), new SaleEvent("s-60", 1000)));
        StoreDayRow monday = dayClose.close(STORE_12, MONDAY);                      // 02:00 Tuesday
        assertThat(monday.status()).isEqualTo(StoreDayStatus.CLOSED);
        assertThat(monday.totalMinor()).isEqualTo(1000);

        upload(event(STORE_12, "term-1", Instant.parse("2026-03-09T21:00:00Z"), new SaleEvent("s-61", 450)));   // arrives 09:00 Tue

        StoreDayRow after = storeDays.find(STORE_12, MONDAY).orElseThrow();
        assertThat(after.totalMinor()).isEqualTo(1000);                              // Monday's stored total unchanged
        assertThat(after.closeHash()).isEqualTo(monday.closeHash());
        List<DayAdjustment> adj = adjustments.findByOriginDay(STORE_12, MONDAY);
        assertThat(adj).singleElement().satisfies(a -> {
            assertThat(a.deltaMinor()).isEqualTo(450);                               // +450 ...
            assertThat(a.appliedDay()).isEqualTo(TUESDAY);                           // ... on Tuesday ...
            assertThat(a.originDay()).isEqualTo(MONDAY);                             // ... linked to Monday
        });
        assertThat(total(STORE_12, TUESDAY)).isEqualTo(450);
    }

    /** Gift card offline: $30 balance, $25 per-card offline limit, $25 spent at each of stores X and Y. */
    @Test
    void giftCardOffline_30DollarCard_25DollarsAtStoresXAndY_overspend20FlaggedAndReported() {
        upload(event("hq", "term-1", Instant.parse("2026-03-09T08:00:00Z"), new GiftCardLoadEvent("card-30", 3000)));

        upload(event("store-x", "term-x", Instant.parse("2026-03-09T09:00:00Z"),
                        new GiftCardRedeemEvent("card-30", 2500, RedemptionMode.OFFLINE)),
               event("store-y", "term-y", Instant.parse("2026-03-09T09:00:00Z"),
                        new GiftCardRedeemEvent("card-30", 2500, RedemptionMode.OFFLINE)));   // stores reconnect

        GiftCard card = giftCards.findById("card-30").orElseThrow();
        assertThat(card.balanceMinor()).isEqualTo(-2000);
        assertThat(card.overspendMinor()).isEqualTo(2000);                           // worst-case overspend is $20
        assertThat(card.offlineCapMinor()).isEqualTo(2500);
        assertThat(card.status()).isEqualTo(GiftCardStatus.OVERDRAWN);               // flagged
        assertThat(queries.exceptions().overdrawnGiftCards()).singleElement().satisfies(o -> {   // reported
            assertThat(o.cardId()).isEqualTo("card-30");
            assertThat(o.totalShortfallMinor()).isEqualTo(2000);
        });
    }

    /** Gift card online: $30 balance, two simultaneous $20 redemptions -> exactly one succeeds, balance $10. */
    @Test
    void giftCardOnline_30DollarCard_twoSimultaneous20DollarRedemptions_exactlyOneSucceeds() throws Exception {
        upload(event("hq", "term-1", Instant.parse("2026-03-09T08:00:00Z"), new GiftCardLoadEvent("card-30", 3000)));

        var redeemA = event("store-a", "term-a", Instant.parse("2026-03-09T12:00:00Z"),
                new GiftCardRedeemEvent("card-30", 2000, RedemptionMode.ONLINE));
        var redeemB = event("store-b", "term-b", Instant.parse("2026-03-09T12:00:00Z"),
                new GiftCardRedeemEvent("card-30", 2000, RedemptionMode.ONLINE));
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<BatchResult>> futures = List.of(
                    pool.submit(() -> { go.await(); return upload(redeemA); }),
                    pool.submit(() -> { go.await(); return upload(redeemB); }));
            go.countDown();
            for (Future<BatchResult> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        List<RedemptionRow> rows = redemptions.findByCard("card-30");
        assertThat(rows.stream().filter(r -> r.outcome() == Outcome.APPLIED)).hasSize(1);
        assertThat(rows.stream().filter(r -> r.outcome() == Outcome.DECLINED)).singleElement()
                .satisfies(r -> assertThat(r.reason()).isEqualTo("INSUFFICIENT_FUNDS"));
        GiftCard card = giftCards.findById("card-30").orElseThrow();
        assertThat(card.balanceMinor()).isEqualTo(1000);                             // $10, no online overspend
        assertThat(card.status()).isEqualTo(GiftCardStatus.ACTIVE);
    }

    /**
     * Loyalty merge: balance 500; offline, store X burns 300 and store Y burns 300 -> -100 whatever the upload
     * order, and the negative-balance policy is applied and LOGGED.
     */
    @Test
    void loyaltyMerge_500Minus300Minus300_isMinus100InAnyUploadOrder_policyAppliedAndLogged() {
        var earn = event("store-w", "term-w", Instant.parse("2026-03-09T08:00:00Z"), new LoyaltyEarnEvent("alice", 500));
        var burnX = event("store-x", "term-x", Instant.parse("2026-03-09T09:00:00Z"), new LoyaltyBurnEvent("alice", 300));
        var burnY = event("store-y", "term-y", Instant.parse("2026-03-09T09:00:00Z"), new LoyaltyBurnEvent("alice", 300));
        upload(earn);
        upload(burnX);
        upload(burnY);                                                               // order: X then Y

        var earnB = event("store-w", "term-w", Instant.parse("2026-03-09T08:00:00Z"), new LoyaltyEarnEvent("bob", 500));
        var burnXb = event("store-x", "term-x", Instant.parse("2026-03-09T09:00:00Z"), new LoyaltyBurnEvent("bob", 300));
        var burnYb = event("store-y", "term-y", Instant.parse("2026-03-09T09:00:00Z"), new LoyaltyBurnEvent("bob", 300));
        upload(burnYb);
        upload(burnXb);
        upload(earnB);                                                               // order: Y, X, then the earn

        for (String customer : List.of("alice", "bob")) {
            var row = loyalty.find(customer).orElseThrow();
            assertThat(row.pTotal() - row.nTotal()).isEqualTo(-100);
            assertThat(row.policyStatus()).isEqualTo(LoyaltyPolicyStatus.FROZEN_NEGATIVE);
            assertThat(policyLog.list.stream()
                    .filter(e -> e.getLevel() == Level.WARN && e.getFormattedMessage().contains(customer)
                            && e.getFormattedMessage().contains("APPLIED") && e.getFormattedMessage().contains("FROZEN_NEGATIVE")))
                    .as("negative-balance policy logged for %s", customer).hasSize(1);
        }
    }

    /** Rebuild: drop the totals read model and rebuild it from the event log -> SHA-256 of the totals table identical. */
    @Test
    void rebuild_totalsTableSha256_identicalBeforeAndAfter() throws Exception {
        upload(event(STORE_12, "term-1", Instant.parse("2026-03-09T12:00:00Z"), new SaleEvent("s-101", 1250)),
               event(STORE_12, "term-1", Instant.parse("2026-03-09T12:25:00Z"), new VoidEvent("s-40")),
               event(STORE_12, "term-2", Instant.parse("2026-03-09T12:20:00Z"), new SaleEvent("s-40", 3000)),
               event(STORE_12, "term-1", Instant.parse("2026-03-09T10:00:00Z"), new ReturnEvent("s-55", 500)),
               event(STORE_12, "term-2", Instant.parse("2026-03-09T09:30:00Z"), new SaleEvent("s-55", 2000)));
        dayClose.close(STORE_12, MONDAY);
        upload(event(STORE_12, "term-1", Instant.parse("2026-03-09T21:00:00Z"), new SaleEvent("s-61", 450)));
        rebuild.createSnapshot();
        upload(event(STORE_12, "term-1", Instant.parse("2026-03-10T10:00:00Z"), new SaleEvent("s-70", 999)));

        String before = totalsTableSha256();
        assertThat(before).hasSize(64);
        assertThat(total(STORE_12, MONDAY)).isEqualTo(2750);                          // 1250 + 0 + (2000 - 500)

        RebuildResult full = rebuild.rebuild(false);                                 // drop + rebuild from the whole log
        assertThat(full.matched()).isTrue();
        assertThat(totalsTableSha256()).isEqualTo(before);

        RebuildResult viaSnapshot = rebuild.rebuild(true);                           // drop + snapshot + tail
        assertThat(viaSnapshot.matched()).isTrue();
        assertThat(viaSnapshot.eventsReplayed()).isLessThan(full.eventsReplayed());
        assertThat(totalsTableSha256()).isEqualTo(before);
    }
}
