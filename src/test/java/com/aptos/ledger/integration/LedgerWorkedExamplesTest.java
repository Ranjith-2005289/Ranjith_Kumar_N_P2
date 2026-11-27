package com.aptos.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.aptos.ledger.application.port.DayAdjustmentRepository;
import com.aptos.ledger.application.port.DayAdjustmentRepository.DayAdjustment;
import com.aptos.ledger.application.port.EventStoreRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.Outcome;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.RedemptionRow;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.application.port.LoyaltyRepository;
import com.aptos.ledger.application.port.LoyaltyRepository.LoyaltyRow;
import com.aptos.ledger.application.port.ParkedReturnRepository;
import com.aptos.ledger.application.port.StoreDayRepository;
import com.aptos.ledger.application.port.StoreDayRepository.StoreDayRow;
import com.aptos.ledger.application.port.TransactionRepository;
import com.aptos.ledger.application.service.BatchIngestionService;
import com.aptos.ledger.application.service.BatchResult;
import com.aptos.ledger.application.service.DayCloseService;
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
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** Real PostgreSQL 16 (Testcontainers) + real Flyway V1 + the full application stack. */
class LedgerWorkedExamplesTest extends AbstractPostgresTest {

    private static final String STORE = "store-1";
    private static final LocalDate D = LocalDate.of(2026, 3, 10);
    private static final Instant T_10AM = Instant.parse("2026-03-10T10:00:00Z");

    @Autowired BatchIngestionService ingestion;
    @Autowired DayCloseService dayClose;
    @Autowired RebuildService rebuild;
    @Autowired EventStoreRepository eventStore;
    @Autowired TransactionRepository transactions;
    @Autowired ParkedReturnRepository parked;
    @Autowired StoreDayRepository storeDays;
    @Autowired DayAdjustmentRepository adjustments;
    @Autowired GiftCardRepository giftCards;
    @Autowired GiftCardRedemptionRepository redemptions;
    @Autowired LoyaltyRepository loyalty;
    @Autowired JdbcTemplate jdbc;

    private long seq;

    @BeforeEach
    void cleanDatabase() {
        // event_log is append-only by trigger; the test harness (superuser) disables it just for the reset.
        jdbc.execute("ALTER TABLE event_log DISABLE TRIGGER USER");
        jdbc.execute("TRUNCATE event_log, transactions, parked_returns, store_days, day_adjustments, gift_cards, "
                + "gift_card_redemptions, loyalty_accounts, ledger_snapshots RESTART IDENTITY CASCADE");
        jdbc.execute("ALTER TABLE event_log ENABLE TRIGGER USER");
        seq = 0;
    }

    // ---------------------------------------------------------------- helpers

    private <T extends PosEvent> EventEnvelope<T> ev(String store, Instant at, T payload) {
        return new EventEnvelope<>(UUID.randomUUID(), UUID.randomUUID(), store, "term-1", ++seq, at, payload);
    }

    private <T extends PosEvent> EventEnvelope<T> ev(Instant at, T payload) {
        return ev(STORE, at, payload);
    }

    @SafeVarargs
    private final BatchResult send(EventEnvelope<? extends PosEvent>... events) {
        return ingestion.ingest(List.of(events));
    }

    private long total(String store, LocalDate day) {
        return storeDays.find(store, day).orElseThrow().totalMinor();
    }

    private long eventLogCount() {
        return eventStore.count();
    }

    // ------------------------------------------------------- 0. schema guards

    @Test
    void eventLogIsAppendOnly() {
        send(ev(T_10AM, new SaleEvent("T-0", 100)));
        assertThatThrownBy(() -> jdbc.update("UPDATE event_log SET store_id = 'x'"))
                .hasRootCauseInstanceOf(SQLException.class).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM event_log")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE event_log CASCADE")).hasMessageContaining("append-only");
        assertThat(eventLogCount()).isEqualTo(1);
    }

    // ------------------------------------------------- 1. duplicate event x3

    @Test
    void duplicateEventUploadedThreeTimesIsCountedOnce() {
        var sale = ev(T_10AM, new SaleEvent("T-1", 4200));

        BatchResult first = send(sale);
        BatchResult second = send(sale);
        BatchResult third = send(sale, sale); // also duplicated inside one batch

        assertThat(first.applied()).isEqualTo(1);
        assertThat(second.duplicates()).isEqualTo(1);
        assertThat(third.duplicates()).isEqualTo(2);
        assertThat(eventLogCount()).isEqualTo(1);
        assertThat(total(STORE, D)).isEqualTo(4200);
        assertThat(transactions.findById("T-1")).isPresent();
    }

    // ------------------------------------------------ 2. void before sale

    @Test
    void voidArrivingBeforeSaleNetsToZero() {
        send(ev(T_10AM.plusSeconds(60), new VoidEvent("T-2")));
        assertThat(parked.countUnresolved()).isEqualTo(1);

        send(ev(T_10AM, new SaleEvent("T-2", 5000)));

        assertThat(transactions.findById("T-2").orElseThrow().status()).isEqualTo(TransactionStatus.VOIDED);
        // Nothing was ever posted, so net revenue is $0 (no store_day row, or a row with total 0).
        assertThat(storeDays.find(STORE, D).map(StoreDayRow::totalMinor).orElse(0L)).isZero();
        assertThat(parked.countUnresolved()).isZero();
    }

    @Test
    void voidAfterSaleReversesAndRepeatedVoidIsNoOp() {
        var sale = ev(T_10AM, new SaleEvent("T-2b", 5000));
        send(sale);
        send(ev(T_10AM.plusSeconds(60), new VoidEvent("T-2b")));
        send(ev(T_10AM.plusSeconds(120), new VoidEvent("T-2b"))); // different event id, same target

        assertThat(transactions.findById("T-2b").orElseThrow().status()).isEqualTo(TransactionStatus.VOIDED);
        assertThat(total(STORE, D)).isZero();
    }

    // ------------------------------------------ 3. orphan return before sale

    @Test
    void orphanReturnIsParkedThenResolvedWhenSaleArrives() {
        send(ev(T_10AM.plusSeconds(600), new ReturnEvent("T-3", 2000)));
        assertThat(parked.countUnresolved()).isEqualTo(1);
        assertThat(transactions.findById("T-3")).isEmpty();
        assertThat(storeDays.find(STORE, D)).isEmpty(); // nothing posted yet

        send(ev(T_10AM, new SaleEvent("T-3", 5000)));

        assertThat(parked.countUnresolved()).isZero();
        assertThat(transactions.findById("T-3").orElseThrow().status()).isEqualTo(TransactionStatus.RETURNED);
        assertThat(total(STORE, D)).isEqualTo(3000); // 5000 sale - 2000 return
    }

    // ------------------------------- 4. sale arriving after the 02:00 day close

    @Test
    void saleArrivingAfterDayCloseBooksForwardAdjustmentAndLeavesClosedDayUntouched() {
        send(ev(T_10AM, new SaleEvent("T-4a", 5000)));
        StoreDayRow closed = dayClose.close(STORE, D);

        assertThat(closed.status()).isEqualTo(StoreDayStatus.CLOSED);
        assertThat(closed.closeHash()).hasSize(64);
        assertThat(storeDays.find(STORE, D.plusDays(1)).orElseThrow().status()).isEqualTo(StoreDayStatus.OPEN);

        // Occurred at 01:30 on Mar 11 (still business day Mar 10) but only reaches the server now.
        send(ev(Instant.parse("2026-03-11T01:30:00Z"), new SaleEvent("T-4b", 3000)));

        StoreDayRow after = storeDays.find(STORE, D).orElseThrow();
        assertThat(after.totalMinor()).isEqualTo(5000);            // untouched
        assertThat(after.closeHash()).isEqualTo(closed.closeHash());
        assertThat(total(STORE, D.plusDays(1))).isEqualTo(3000);   // booked forward
        List<DayAdjustment> adj = adjustments.findByStore(STORE);
        assertThat(adj).hasSize(1);
        assertThat(adj.get(0).originDay()).isEqualTo(D);
        assertThat(adj.get(0).appliedDay()).isEqualTo(D.plusDays(1));
        assertThat(adj.get(0).deltaMinor()).isEqualTo(3000);
    }

    @Test
    void voidOfSaleFromClosedDayBooksNegativeAdjustmentOnOpenDay() {
        send(ev(T_10AM, new SaleEvent("T-4c", 5000)));
        dayClose.close(STORE, D);

        send(ev(Instant.parse("2026-03-11T09:00:00Z"), new VoidEvent("T-4c")));

        assertThat(total(STORE, D)).isEqualTo(5000);
        assertThat(total(STORE, D.plusDays(1))).isEqualTo(-5000);
        assertThat(adjustments.findByStore(STORE)).singleElement()
                .satisfies(a -> assertThat(a.originDay()).isEqualTo(D));
    }

    // -------------------------------------------------- 5a. offline double spend

    @Test
    void offlineDoubleSpendAcrossTwoStoresOverdrawsByTwentyDollars() {
        send(ev("hq", T_10AM, new GiftCardLoadEvent("GC-1", 3000)));

        send(ev("store-x", T_10AM, new GiftCardRedeemEvent("GC-1", 2500, RedemptionMode.OFFLINE)),
             ev("store-y", T_10AM.plusSeconds(5), new GiftCardRedeemEvent("GC-1", 2500, RedemptionMode.OFFLINE)));

        GiftCard card = giftCards.findById("GC-1").orElseThrow();
        assertThat(card.balanceMinor()).isEqualTo(-2000);
        assertThat(card.status()).isEqualTo(GiftCardStatus.OVERDRAWN);

        List<RedemptionRow> rows = redemptions.findByCard("GC-1");
        assertThat(rows).hasSize(2).allMatch(r -> r.outcome() == Outcome.APPLIED && r.flag() == null);
        assertThat(rows.stream().mapToLong(RedemptionRow::shortfallMinor).sum()).isEqualTo(2000);

        // Online redemptions are declined while overdrawn...
        send(ev("store-z", T_10AM.plusSeconds(60), new GiftCardRedeemEvent("GC-1", 100, RedemptionMode.ONLINE)));
        assertThat(redemptions.findByCard("GC-1")).last()
                .satisfies(r -> {
                    assertThat(r.outcome()).isEqualTo(Outcome.DECLINED);
                    assertThat(r.reason()).isEqualTo("INSUFFICIENT_FUNDS");
                });

        // ...until reloaded to a non-negative balance.
        send(ev("hq", T_10AM.plusSeconds(120), new GiftCardLoadEvent("GC-1", 5000)));
        assertThat(giftCards.findById("GC-1").orElseThrow().status()).isEqualTo(GiftCardStatus.ACTIVE);
        send(ev("store-z", T_10AM.plusSeconds(180), new GiftCardRedeemEvent("GC-1", 100, RedemptionMode.ONLINE)));
        assertThat(giftCards.findById("GC-1").orElseThrow().balanceMinor()).isEqualTo(2900);
    }

    @Test
    void offlineRedemptionAboveCapIsAcceptedAndFlagged() {
        send(ev(T_10AM, new GiftCardLoadEvent("GC-2", 10_000)));
        send(ev(T_10AM.plusSeconds(1), new GiftCardRedeemEvent("GC-2", 3000, RedemptionMode.OFFLINE)));

        assertThat(redemptions.findByCard("GC-2")).singleElement().satisfies(r -> {
            assertThat(r.outcome()).isEqualTo(Outcome.APPLIED);
            assertThat(r.flag()).isEqualTo("CAP_EXCEEDED_OFFLINE");
        });
        assertThat(giftCards.findById("GC-2").orElseThrow().balanceMinor()).isEqualTo(7000);
    }

    // ---------------------------------------- 5b. concurrent online double spend

    @Test
    void concurrentOnlineDoubleSpendExactlyOneSucceeds() throws Exception {
        send(ev(T_10AM, new GiftCardLoadEvent("GC-3", 3000)));

        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<BatchResult>> tasks = new ArrayList<>();
            for (String store : List.of("store-a", "store-b")) {
                var redeem = ev(store, T_10AM.plusSeconds(10), new GiftCardRedeemEvent("GC-3", 2000, RedemptionMode.ONLINE));
                tasks.add(() -> {
                    go.await();
                    return ingestion.ingest(List.of(redeem));
                });
            }
            List<Future<BatchResult>> futures = tasks.stream().map(pool::submit).toList();
            go.countDown();
            for (Future<BatchResult> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        List<RedemptionRow> rows = redemptions.findByCard("GC-3");
        assertThat(rows).hasSize(2);
        assertThat(rows.stream().filter(r -> r.outcome() == Outcome.APPLIED)).hasSize(1);
        assertThat(rows.stream().filter(r -> r.outcome() == Outcome.DECLINED)).hasSize(1);
        assertThat(giftCards.findById("GC-3").orElseThrow().balanceMinor()).isEqualTo(1000);
    }

    // ----------------------------------------------------------- 6. loyalty

    @Test
    void loyaltyConvergesRegardlessOfArrivalOrder() {
        int[][] permutations = {{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}};
        int n = 0;
        for (int[] perm : permutations) {
            String customer = "cust-" + n++;
            List<EventEnvelope<? extends PosEvent>> events = List.of(
                    ev(T_10AM, new LoyaltyEarnEvent(customer, 500)),
                    ev(T_10AM.plusSeconds(1), new LoyaltyBurnEvent(customer, 300)),
                    ev(T_10AM.plusSeconds(2), new LoyaltyBurnEvent(customer, 300)));
            for (int idx : perm) {
                send(events.get(idx));
            }
            LoyaltyRow row = loyalty.find(customer).orElseThrow();
            assertThat(row.pTotal()).isEqualTo(500);
            assertThat(row.nTotal()).isEqualTo(600);
            assertThat(row.netBalance()).isEqualTo(-100);
            assertThat(row.policyStatus()).isEqualTo(LoyaltyPolicyStatus.FROZEN_NEGATIVE);
        }
    }

    @Test
    void loyaltyUnfreezesWhenNetBalanceReturnsToNonNegative() {
        send(ev(T_10AM, new LoyaltyBurnEvent("cust-u", 100)));
        assertThat(loyalty.find("cust-u").orElseThrow().policyStatus()).isEqualTo(LoyaltyPolicyStatus.FROZEN_NEGATIVE);
        send(ev(T_10AM.plusSeconds(1), new LoyaltyEarnEvent("cust-u", 100)));
        assertThat(loyalty.find("cust-u").orElseThrow().policyStatus()).isEqualTo(LoyaltyPolicyStatus.ACTIVE);
    }

    // ------------------------------------------- 7. rebuild & snapshot rebuild

    @Test
    void fullRebuildAndSnapshotRebuildProduceIdenticalSha256() {
        // Phase 1: a mix of everything, including late/out-of-order arrivals and a day close.
        send(ev(T_10AM, new SaleEvent("R-1", 5000)),
             ev(T_10AM.plusSeconds(1), new SaleEvent("R-2", 1200)),
             ev(T_10AM.plusSeconds(2), new VoidEvent("R-2")),
             ev(T_10AM.plusSeconds(3), new ReturnEvent("R-3", 700)),     // orphan, parked
             ev(T_10AM.plusSeconds(4), new VoidEvent("R-4")),            // void before sale
             ev(T_10AM.plusSeconds(5), new SaleEvent("R-3", 2500)),      // resolves parked return
             ev(T_10AM.plusSeconds(6), new SaleEvent("R-4", 900)),       // resolves parked void
             ev("hq", T_10AM, new GiftCardLoadEvent("GC-R", 3000)),
             ev("store-x", T_10AM, new GiftCardRedeemEvent("GC-R", 2500, RedemptionMode.OFFLINE)),
             ev("store-y", T_10AM, new GiftCardRedeemEvent("GC-R", 2500, RedemptionMode.OFFLINE)),
             ev(T_10AM, new LoyaltyEarnEvent("cust-r", 500)),
             ev(T_10AM, new LoyaltyBurnEvent("cust-r", 300)));
        dayClose.close(STORE, D);

        var snapshot = rebuild.createSnapshot();
        assertThat(snapshot.stateHash()).hasSize(64).isEqualTo(rebuild.currentStateHash());

        // Phase 2 (after the snapshot): late events hitting the closed day, more cards/loyalty.
        send(ev(Instant.parse("2026-03-11T01:00:00Z"), new SaleEvent("R-5", 4000)),   // forward adjustment
             ev(Instant.parse("2026-03-11T09:00:00Z"), new VoidEvent("R-1")),         // negative adjustment
             ev(Instant.parse("2026-03-11T09:00:01Z"), new SaleEvent("R-6", 800)),
             ev("hq", T_10AM, new GiftCardLoadEvent("GC-R", 5000)),
             ev(T_10AM, new LoyaltyBurnEvent("cust-r", 300)));
        dayClose.close(STORE, D.plusDays(1));

        String liveHash = rebuild.currentStateHash();
        long totalEvents = eventStore.count();

        RebuildResult full = rebuild.rebuild(false);
        RebuildResult viaSnapshot = rebuild.rebuild(true);

        assertThat(full.matched()).isTrue();
        assertThat(full.beforeHash()).isEqualTo(liveHash);
        assertThat(full.afterHash()).isEqualTo(liveHash);
        assertThat(full.eventsReplayed()).isEqualTo(totalEvents);

        assertThat(viaSnapshot.matched()).isTrue();
        assertThat(viaSnapshot.afterHash()).isEqualTo(liveHash);
        assertThat(viaSnapshot.eventsReplayed()).isLessThan(totalEvents).isPositive();

        // sanity on the rebuilt numbers: day 1 closed at 5000+0(R-2 void)+0(R-4 void)+(2500-700)=6800... plus R-1 etc.
        assertThat(storeDays.find(STORE, D).orElseThrow().status()).isEqualTo(StoreDayStatus.CLOSED);
        assertThat(adjustments.findByStore(STORE)).hasSize(2);
    }
}
