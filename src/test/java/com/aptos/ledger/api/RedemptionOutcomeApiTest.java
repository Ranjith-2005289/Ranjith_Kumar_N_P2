package com.aptos.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.aptos.ledger.integration.AbstractPostgresTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

/** The till gets its APPLIED/DECLINED answer in the POST /events/batch response itself. */
@AutoConfigureMockMvc
class RedemptionOutcomeApiTest extends AbstractPostgresTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void reset() {
        resetDatabase(jdbc);
    }

    private static String event(UUID id, String store, String payload) {
        return """
                {"eventId":"%s","storeId":"%s","terminalId":"t1","seq":1,"occurredAt":"2026-03-10T10:00:00Z","payload":%s}
                """.formatted(id, store, payload);
    }

    private static String batch(String... events) {
        return "{\"batchId\":\"%s\",\"events\":[%s]}".formatted(UUID.randomUUID(), String.join(",", events));
    }

    private static String load(String card, long cents) {
        return event(UUID.randomUUID(), "hq", "{\"type\":\"GIFT_CARD_LOAD\",\"cardId\":\"%s\",\"amountMinor\":%d}".formatted(card, cents));
    }

    private static String redeem(UUID id, String store, String card, long cents, String mode) {
        return event(id, store, "{\"type\":\"GIFT_CARD_REDEEM\",\"cardId\":\"%s\",\"amountMinor\":%d,\"mode\":\"%s\"}"
                .formatted(card, cents, mode));
    }

    private JsonNode postBatch(String body) throws Exception {
        String json = mvc.perform(post("/api/v1/events/batch").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return mapper.readTree(json);
    }

    @Test
    void twoSimultaneousOnline20DollarRedemptionsOnA30DollarCard_oneResponseSaysApplied_theOtherDeclined() throws Exception {
        postBatch(batch(load("GC", 3000)));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<JsonNode>> responses = new ArrayList<>();
        for (String store : List.of("store-A", "store-B")) {
            responses.add(pool.submit(() -> {
                go.await();
                return postBatch(batch(redeem(UUID.randomUUID(), store, "GC", 2000, "ONLINE")));
            }));
        }
        go.countDown();
        List<JsonNode> results = new ArrayList<>();
        for (Future<JsonNode> f : responses) {
            results.add(f.get());
        }
        pool.shutdown();

        List<JsonNode> outcomes = results.stream().map(r -> r.path("redemptionOutcomes").get(0)).toList();
        assertThat(outcomes).extracting(o -> o.path("outcome").asText()).containsExactlyInAnyOrder("APPLIED", "DECLINED");
        JsonNode declined = outcomes.stream().filter(o -> "DECLINED".equals(o.path("outcome").asText())).findFirst().orElseThrow();
        assertThat(declined.path("reason").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(declined.path("cardId").asText()).isEqualTo("GC");
        assertThat(declined.path("balanceMinor").asLong()).isEqualTo(1000);             // $10 left, never overspent
        JsonNode applied = outcomes.stream().filter(o -> "APPLIED".equals(o.path("outcome").asText())).findFirst().orElseThrow();
        assertThat(applied.path("balanceMinor").asLong()).isEqualTo(1000);
        assertThat(applied.has("reason")).isFalse();                                     // omitted when null
    }

    @Test
    void existingFieldsAreUnchangedAndTheListIsOmittedWhenThereIsNoRedemption() throws Exception {
        JsonNode r = postBatch(batch(load("GC", 3000)));

        assertThat(r.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("batchId", "acceptedCount", "duplicateCount", "parkedCount", "instanceId");
        assertThat(r.path("acceptedCount").asInt()).isEqualTo(1);
    }

    @Test
    void oneBatchReportsEveryRedemptionInOrder_withTheRunningBalanceAtCommit() throws Exception {
        UUID first = UUID.randomUUID(), second = UUID.randomUUID(), offline = UUID.randomUUID();
        postBatch(batch(load("GC", 3000)));

        mvc.perform(post("/api/v1/events/batch").contentType(MediaType.APPLICATION_JSON)
                        .content(batch(redeem(first, "web", "GC", 2000, "ONLINE"), redeem(second, "web", "GC", 2000, "ONLINE"),
                                redeem(offline, "X", "GC", 2500, "OFFLINE"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.acceptedCount", is(3)))
                .andExpect(jsonPath("$.redemptionOutcomes", hasSize(3)))
                .andExpect(jsonPath("$.redemptionOutcomes[0].eventId", is(first.toString())))
                .andExpect(jsonPath("$.redemptionOutcomes[0].outcome", is("APPLIED")))
                .andExpect(jsonPath("$.redemptionOutcomes[1].outcome", is("DECLINED")))
                .andExpect(jsonPath("$.redemptionOutcomes[1].reason", is("INSUFFICIENT_FUNDS")))
                .andExpect(jsonPath("$.redemptionOutcomes[2].outcome", is("APPLIED")))   // offline: always accepted
                .andExpect(jsonPath("$.redemptionOutcomes[2].shortfallMinor", is(1500)))
                .andExpect(jsonPath("$.redemptionOutcomes[2].balanceMinor", is(-1500)));
    }

    @Test
    void aReplayedBatchReturnsTheOriginalOutcomes() throws Exception {
        UUID id = UUID.randomUUID();
        postBatch(batch(load("GC", 3000)));
        String body = batch(redeem(id, "web", "GC", 5000, "ONLINE"));

        JsonNode firstTry = postBatch(body);
        JsonNode retry = postBatch(body);

        assertThat(firstTry.path("acceptedCount").asInt()).isEqualTo(1);
        assertThat(retry.path("duplicateCount").asInt()).isEqualTo(1);
        assertThat(retry.path("redemptionOutcomes").get(0).path("outcome").asText()).isEqualTo("DECLINED");
        assertThat(retry.path("redemptionOutcomes").get(0).path("reason").asText()).isEqualTo("INSUFFICIENT_FUNDS");
    }

    @Test
    void aCardLoadCanCarryItsOwnOverspendLimit_andBadValuesAreRejected() throws Exception {
        postBatch(batch(event(UUID.randomUUID(), "hq",
                "{\"type\":\"GIFT_CARD_LOAD\",\"cardId\":\"VIP\",\"amountMinor\":3000,\"overspendLimitMinor\":500}")));

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/gift-cards/VIP"))
                .andExpect(jsonPath("$.overspendLimitMinor", is(500)));
        mvc.perform(post("/api/v1/events/batch").contentType(MediaType.APPLICATION_JSON).content(batch(event(UUID.randomUUID(), "hq",
                        "{\"type\":\"GIFT_CARD_LOAD\",\"cardId\":\"X\",\"amountMinor\":3000,\"overspendLimitMinor\":-1}"))))
                .andExpect(status().isBadRequest());
    }
}
