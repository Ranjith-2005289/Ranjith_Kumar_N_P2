package com.aptos.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.aptos.ledger.application.port.GiftCardLeaseRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.Outcome;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.RedemptionRow;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.application.service.BatchIngestionService;
import com.aptos.ledger.application.service.GiftCardLeaseService;
import com.aptos.ledger.application.service.GiftCardLeaseService.LeaseView;
import com.aptos.ledger.application.service.RebuildResult;
import com.aptos.ledger.application.service.RebuildService;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.GiftCardLease;
import com.aptos.ledger.domain.GiftCardStatus;
import com.aptos.ledger.domain.PosEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardLoadEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardRedeemEvent;
import com.aptos.ledger.domain.RedemptionMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Store balance leases (escrow): total offline overspend per card can never exceed the card's overspend limit
 * ($25 by default) for terminals that spend within their lease, however many stores are offline.
 */
@AutoConfigureMockMvc
class GiftCardLeaseTest extends AbstractPostgresTest {

    private static final Instant AT = Instant.parse("2026-03-09T10:00:00Z");

    @Autowired GiftCardLeaseService leaseService;
    @Autowired BatchIngestionService ingestion;
    @Autowired GiftCardRepository cards;
    @Autowired GiftCardLeaseRepository leases;
    @Autowired GiftCardRedemptionRepository redemptions;
    @Autowired RebuildService rebuild;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    private long seq;

    @BeforeEach
    void reset() {
        resetDatabase(jdbc);
        seq = 0;
    }

    // ------------------------------------------------------------------ helpers

    private void send(String store, PosEvent payload) {
        ingestion.ingest(List.of(new EventEnvelope<>(UUID.randomUUID(), UUID.randomUUID(), store, store + "-T1", ++seq,
                AT.plusSeconds(seq), payload)));
    }

    private void load(String card, long cents) {
        send("hq", new GiftCardLoadEvent(card, cents));
    }

    private void offline(String store, String card, long cents) {
        send(store, new GiftCardRedeemEvent(card, cents, RedemptionMode.OFFLINE));
    }

    private void online(String store, String card, long cents) {
        send(store, new GiftCardRedeemEvent(card, cents, RedemptionMode.ONLINE));
    }

    private long lease(String card, String store, long requested) {
        return leaseService.requestLease(card, store, requested, null).leaseGrantedMinor();
    }

    private GiftCard card(String id) {
        return cards.findById(id).orElseThrow();
    }

    private List<RedemptionRow> flagged(String card) {
        return redemptions.findByCard(card).stream().filter(r -> r.flag() != null).toList();
    }

    // ------------------------------------------------------------------ the hard cap

    @Test
    void leasesAreGrantedOutOfBalancePlusLimitAndTheLastStoreGetsOnlyTheRemainder() {
        load("GC", 3000);                                          // pool = 30.00 + 25.00 overspend limit = 55.00

        assertThat(lease("GC", "X", 2500)).isEqualTo(2500);
        assertThat(lease("GC", "Y", 2500)).isEqualTo(2500);
        assertThat(lease("GC", "Z", 2500)).isEqualTo(500);         // only $5 left in the pool
        assertThat(lease("GC", "W", 2500)).isZero();               // nothing left: a fourth store must decline offline

        assertThat(leases.findByCard("GC")).extracting(GiftCardLease::storeId, GiftCardLease::grantedMinor)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("W", 0L), org.assertj.core.groups.Tuple.tuple("X", 2500L),
                        org.assertj.core.groups.Tuple.tuple("Y", 2500L), org.assertj.core.groups.Tuple.tuple("Z", 500L));
        assertThat(leases.sumUnusedMinor("GC")).isEqualTo(5500);   // = balance + limit, exactly
    }

    @Test
    void fiveOfflineStoresSpendingTheirWholeLeaseNeverOverspendMoreThanTheLimit() {
        load("GC", 3000);
        List<String> stores = List.of("S1", "S2", "S3", "S4", "S5");
        stores.forEach(s -> lease("GC", s, 2500));

        // every store tries to spend $25 offline; a compliant terminal only spends what its lease covers
        for (String s : stores) {
            long allowed = leases.find("GC", s).orElseThrow().remainingMinor();
            if (allowed > 0) {
                offline(s, "GC", allowed);
            }
        }

        GiftCard gc = card("GC");
        assertThat(gc.balanceMinor()).isEqualTo(-2500);            // exactly -limit: the cap is reached, never passed
        assertThat(gc.overspendMinor()).isEqualTo(2500).isLessThanOrEqualTo(gc.overspendLimitMinor());
        assertThat(gc.status()).isEqualTo(GiftCardStatus.OVERDRAWN);
        assertThat(flagged("GC")).isEmpty();                       // nobody exceeded a lease
    }

    @Test
    void theWorkedExample_30DollarCard_25DollarsAtEachOfTwoOfflineStores_overspend20_withinTheLimit() {
        load("GC", 3000);
        lease("GC", "X", 2500);
        lease("GC", "Y", 2500);

        offline("X", "GC", 2500);
        offline("Y", "GC", 2500);

        GiftCard gc = card("GC");
        assertThat(gc.balanceMinor()).isEqualTo(-2000);
        assertThat(gc.status()).isEqualTo(GiftCardStatus.OVERDRAWN);
        assertThat(gc.overspendMinor()).isEqualTo(2000).isLessThanOrEqualTo(2500);
        assertThat(flagged("GC")).isEmpty();
    }

    @Test
    void aStoreSpendingMoreThanItsLeaseIsAcceptedButFlagged() {
        load("GC", 3000);
        lease("GC", "X", 2500);
        lease("GC", "Y", 2500);
        lease("GC", "Z", 2500);                                    // gets only 500

        offline("Z", "GC", 2500);                                  // a non-compliant terminal ignores its $5 lease

        assertThat(flagged("GC")).singleElement().satisfies(r -> {
            assertThat(r.flag()).isEqualTo("CAP_EXCEEDED_OFFLINE");
            assertThat(r.outcome()).isEqualTo(Outcome.APPLIED);    // the customer already left: always accepted
            assertThat(r.storeId()).isEqualTo("Z");
        });
        assertThat(leases.find("GC", "Z").orElseThrow().remainingMinor()).isZero();
    }

    @Test
    void legacyTerminalsWithoutALeaseDrawOnThePoolAndAreFlaggedOnceItIsExhausted() {
        load("GC", 3000);

        offline("X", "GC", 2500);                                  // balance 500
        offline("Y", "GC", 2500);                                  // balance -2000: still within the $25 limit
        assertThat(flagged("GC")).isEmpty();

        offline("Z", "GC", 2500);                                  // balance -4500: beyond the limit
        assertThat(flagged("GC")).singleElement().satisfies(r -> assertThat(r.storeId()).isEqualTo("Z"));
        assertThat(leases.findByCard("GC")).isEmpty();             // no lease rows are invented for legacy callers
    }

    @Test
    void aSingleOfflineRedemptionAboveTheTerminalCapIsStillFlaggedWhenTheCardIsRich() {
        load("RICH", 100_000);
        offline("X", "RICH", 3000);                                // > 2500 per-terminal cap, no lease
        assertThat(flagged("RICH")).hasSize(1);
    }

    // ------------------------------------------------------------------ online stays exact

    @Test
    void onlineRedemptionCannotSpendFundsEscrowedForOfflineStores() {
        load("GC", 3000);
        lease("GC", "X", 2500);
        lease("GC", "Y", 2500);                                    // 5000 of the 5500 pool is promised offline

        online("web", "GC", 2000);                                 // 30 - 20 + 25 = 35 < 50 promised

        assertThat(card("GC").balanceMinor()).isEqualTo(3000);     // untouched
        assertThat(redemptions.findByCard("GC")).singleElement().satisfies(r -> {
            assertThat(r.outcome()).isEqualTo(Outcome.DECLINED);
            assertThat(r.reason()).isEqualTo("FUNDS_LEASED_TO_OFFLINE_STORES");
        });
    }

    @Test
    void onlineRedemptionStillWorksWhenTheCardCoversEveryLease() {
        load("GC", 10_000);
        lease("GC", "X", 2500);

        online("web", "GC", 2000);                                 // 100 - 20 + 25 = 105 >= 25 promised

        assertThat(card("GC").balanceMinor()).isEqualTo(8000);
        assertThat(redemptions.findByCard("GC")).singleElement().satisfies(r -> assertThat(r.outcome()).isEqualTo(Outcome.APPLIED));
    }

    @Test
    void onceOfflineStoresHaveSpentTheirLeasesTheEscrowIsReleased() {
        load("GC", 10_000);
        lease("GC", "X", 2500);
        offline("X", "GC", 2500);                                  // lease fully used: balance 7500, nothing promised

        online("web", "GC", 7500);                                 // the exact remaining balance is redeemable online

        assertThat(card("GC").balanceMinor()).isZero();
    }

    @Test
    void theTwoSimultaneousOnlineRedemptionsExampleIsUnchangedWithoutLeases() {
        load("GC", 3000);
        online("a", "GC", 2000);
        online("b", "GC", 2000);

        assertThat(card("GC").balanceMinor()).isEqualTo(1000);
        assertThat(redemptions.findByCard("GC")).extracting(RedemptionRow::outcome)
                .containsExactlyInAnyOrder(Outcome.APPLIED, Outcome.DECLINED);
    }

    // ------------------------------------------------------------------ idempotency, concurrency, rebuild

    @Test
    void aRetriedLeaseRequestWithTheSameRequestIdIsAGrantedOnlyOnce() {
        load("GC", 3000);
        UUID requestId = UUID.randomUUID();

        LeaseView first = leaseService.requestLease("GC", "X", 2500, requestId);
        LeaseView retry = leaseService.requestLease("GC", "X", 2500, requestId);

        assertThat(first.leaseGrantedMinor()).isEqualTo(2500);
        assertThat(retry.leaseGrantedMinor()).isEqualTo(2500);     // not 5000
        assertThat(leases.sumUnusedMinor("GC")).isEqualTo(2500);
    }

    @Test
    void aSecondRequestFromTheSameStoreTopsUpTheLease() {
        load("GC", 3000);
        assertThat(lease("GC", "X", 1000)).isEqualTo(1000);
        assertThat(lease("GC", "X", 1000)).isEqualTo(2000);
    }

    @Test
    void fiveStoresRequestingConcurrentlyNeverGetMoreThanThePoolInTotal() throws Exception {
        load("GC", 3000);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Long>> results = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            String store = "S" + i;
            results.add(pool.submit(() -> {
                go.await();
                return leaseService.requestLease("GC", store, 2500, null).leaseGrantedMinor();
            }));
        }
        go.countDown();
        long granted = 0;
        for (Future<Long> f : results) {
            granted += f.get();
        }
        pool.shutdown();

        assertThat(granted).isEqualTo(5500);                       // the whole pool, handed out exactly once
        assertThat(leases.sumUnusedMinor("GC")).isEqualTo(5500);
    }

    @Test
    void rebuildReproducesEveryLeaseGrantAndItsUsageExactly() {
        load("GC", 3000);
        lease("GC", "X", 2500);
        lease("GC", "Y", 2500);
        lease("GC", "Z", 2500);
        offline("X", "GC", 2500);
        offline("Y", "GC", 1000);
        online("web", "GC", 500);                                  // declined: funds are escrowed
        List<GiftCardLease> before = leases.findByCard("GC");

        RebuildResult full = rebuild.rebuild(false);
        rebuild.createSnapshot();
        RebuildResult viaSnapshot = rebuild.rebuild(true);

        assertThat(full.matched()).isTrue();
        assertThat(viaSnapshot.matched()).isTrue();
        assertThat(leases.findByCard("GC")).isEqualTo(before);
        assertThat(card("GC").overspendLimitMinor()).isEqualTo(2500);
    }

    // ------------------------------------------------------------------ HTTP API

    @Test
    void postLeaseReturnsTheStoreLeaseAndGiftCardViewListsLeasesAndTheLimit() throws Exception {
        load("GC", 3000);

        mvc.perform(post("/api/v1/gift-cards/GC/leases").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"storeId\":\"X\",\"requestedMinor\":2500}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cardId", is("GC")))
                .andExpect(jsonPath("$.storeId", is("X")))
                .andExpect(jsonPath("$.requestedMinor", is(2500)))
                .andExpect(jsonPath("$.leaseGrantedMinor", is(2500)))
                .andExpect(jsonPath("$.leaseUsedMinor", is(0)))
                .andExpect(jsonPath("$.balanceMinor", is(3000)))
                .andExpect(jsonPath("$.overspendLimitMinor", is(2500)));

        offline("X", "GC", 1000);

        mvc.perform(get("/api/v1/gift-cards/GC"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceMinor", is(2000)))       // pre-existing fields are unchanged
                .andExpect(jsonPath("$.overspendMinor", is(0)))
                .andExpect(jsonPath("$.status", is("ACTIVE")))
                .andExpect(jsonPath("$.offlineCapMinor", is(2500)))
                .andExpect(jsonPath("$.redemptions", hasSize(1)))
                .andExpect(jsonPath("$.overspendLimitMinor", is(2500)))
                .andExpect(jsonPath("$.leases", hasSize(1)))
                .andExpect(jsonPath("$.leases[0].storeId", is("X")))
                .andExpect(jsonPath("$.leases[0].grantedMinor", is(2500)))
                .andExpect(jsonPath("$.leases[0].usedMinor", is(1000)));
    }

    @Test
    void postLeaseValidatesItsBody() throws Exception {
        for (String bad : new String[] {
                "{\"storeId\":\"X\",\"requestedMinor\":0}", "{\"storeId\":\"X\",\"requestedMinor\":-5}",
                "{\"storeId\":\"\",\"requestedMinor\":100}", "{\"requestedMinor\":100}", "{\"storeId\":\"X\"}",
                "{\"storeId\":\"X\",\"requestedMinor\":9999999999999}"}) {
            mvc.perform(post("/api/v1/gift-cards/GC/leases").contentType(MediaType.APPLICATION_JSON).content(bad))
                    .andExpect(status().isBadRequest());
        }
    }

    @Test
    void leaseControlEventsCannotBeSmuggledIntoAnEventBatch() throws Exception {
        String body = """
                {"batchId":"%s","events":[{"eventId":"%s","storeId":"X","terminalId":"t","seq":1,
                 "occurredAt":"2026-03-09T10:00:00Z","payload":{"type":"GIFT_CARD_LEASE","cardId":"GC","requestedMinor":100}}]}
                """.formatted(UUID.randomUUID(), UUID.randomUUID());
        mvc.perform(post("/api/v1/events/batch").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", containsString("/api/v1/gift-cards/{cardId}/leases")));
    }
}
