package com.aptos.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.aptos.ledger.application.port.GiftCardLeaseRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository;
import com.aptos.ledger.application.port.GiftCardRedemptionRepository.RedemptionRow;
import com.aptos.ledger.application.port.GiftCardRepository;
import com.aptos.ledger.application.service.BatchIngestionService;
import com.aptos.ledger.application.service.GiftCardLeaseService;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.GiftCard;
import com.aptos.ledger.domain.PosEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardLoadEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardRedeemEvent;
import com.aptos.ledger.domain.RedemptionMode;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * The hard overspend cap comes from configuration ({@code ledger.gift-card.default-overspend-limit-minor}, env var
 * {@code GIFT_CARD_OVERSPEND_LIMIT_MINOR}), not from a SQL default: this context runs with 1000 instead of 2500.
 */
@TestPropertySource(properties = "ledger.gift-card.default-overspend-limit-minor=1000")
class GiftCardOverspendLimitConfigTest extends AbstractPostgresTest {

    @Autowired BatchIngestionService ingestion;
    @Autowired GiftCardLeaseService leaseService;
    @Autowired GiftCardRepository cards;
    @Autowired GiftCardLeaseRepository leases;
    @Autowired GiftCardRedemptionRepository redemptions;
    @Autowired com.aptos.ledger.application.service.RebuildService rebuild;
    @Autowired JdbcTemplate jdbc;

    private long seq;

    @BeforeEach
    void reset() {
        resetDatabase(jdbc);
        seq = 0;
    }

    private void send(String store, PosEvent payload) {
        ingestion.ingest(List.of(new EventEnvelope<>(UUID.randomUUID(), UUID.randomUUID(), store, store + "-T1", ++seq,
                Instant.parse("2026-03-09T10:00:00Z").plusSeconds(seq), payload)));
    }

    private long lease(String card, String store) {
        return leaseService.requestLease(card, store, 2500, null).leaseGrantedMinor();
    }

    @Test
    void aNewlyLoadedCardGetsTheConfiguredDefaultLimit() {
        send("hq", new GiftCardLoadEvent("GC", 3000));

        assertThat(cards.findById("GC").orElseThrow().overspendLimitMinor()).isEqualTo(1000);   // not 2500
        assertThat(jdbc.queryForObject("SELECT column_default FROM information_schema.columns "
                + "WHERE table_name='gift_cards' AND column_name='overspend_limit_minor'", String.class)).isEqualTo("2500");
    }

    @Test
    void theConfiguredLimitIsTheCapThatLeasesEnforce() {
        send("hq", new GiftCardLoadEvent("GC", 3000));                       // pool = 3000 + 1000

        assertThat(lease("GC", "X")).isEqualTo(2500);
        assertThat(lease("GC", "Y")).isEqualTo(1500);                        // 4000 - 2500, where the 2500 default gives 2500
        assertThat(lease("GC", "Z")).isZero();

        send("X", new GiftCardRedeemEvent("GC", 2500, RedemptionMode.OFFLINE));
        send("Y", new GiftCardRedeemEvent("GC", 1500, RedemptionMode.OFFLINE));

        GiftCard gc = cards.findById("GC").orElseThrow();
        assertThat(gc.balanceMinor()).isEqualTo(-1000);                      // exactly -limit
        assertThat(gc.overspendMinor()).isEqualTo(1000);
        assertThat(redemptions.findByCard("GC")).extracting(RedemptionRow::flag).containsOnlyNulls();
    }

    @Test
    void anExplicitLimitOnTheLoadEventOverridesTheConfiguredDefault() {
        send("hq", new GiftCardLoadEvent("VIP", 3000, 500L));                // pool = 3500
        send("hq", new GiftCardLoadEvent("ZERO", 3000, 0L));                 // no overspend allowed at all

        assertThat(cards.findById("VIP").orElseThrow().overspendLimitMinor()).isEqualTo(500);
        assertThat(lease("VIP", "X")).isEqualTo(2500);
        assertThat(lease("VIP", "Y")).isEqualTo(1000);                       // 3500 - 2500
        assertThat(cards.findById("ZERO").orElseThrow().overspendLimitMinor()).isZero();
        assertThat(lease("ZERO", "X")).isEqualTo(2500);
        assertThat(lease("ZERO", "Y")).isEqualTo(500);                       // pool is just the 3000 balance
    }

    @Test
    void anExplicitLimitIsIgnoredOnceLeasesHaveBeenGranted() {
        send("hq", new GiftCardLoadEvent("GC", 3000));
        lease("GC", "X");

        send("hq", new GiftCardLoadEvent("GC", 1000, 9999L));                // would shrink/grow the pool under a lease

        assertThat(cards.findById("GC").orElseThrow().overspendLimitMinor()).isEqualTo(1000);
        assertThat(cards.findById("GC").orElseThrow().balanceMinor()).isEqualTo(4000);   // the load itself still applies
    }

    @Test
    void aLimitSetOnTheLoadSurvivesARebuild() {
        send("hq", new GiftCardLoadEvent("VIP", 3000, 500L));
        lease("VIP", "X");

        var result = rebuild.rebuild(false);

        assertThat(result.matched()).isTrue();
        assertThat(cards.findById("VIP").orElseThrow().overspendLimitMinor()).isEqualTo(500);
        assertThat(leases.sumUnusedMinor("VIP")).isEqualTo(2500);
    }
}
