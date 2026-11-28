package com.aptos.ledger.api;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.aptos.ledger.integration.AbstractPostgresTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@AutoConfigureMockMvc
@TestPropertySource(properties = "ledger.instance-id=test-replica")
class LedgerApiTest extends AbstractPostgresTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() {
        resetDatabase(jdbc);
    }

    // ------------------------------------------------------------ helpers

    private static String event(String payload) {
        return event("store-1", "2026-03-10T10:00:00Z", payload);
    }

    private static String event(String store, String at, String payload) {
        return """
                {"eventId":"%s","storeId":"%s","terminalId":"t1","seq":1,"occurredAt":"%s","payload":%s}
                """.formatted(UUID.randomUUID(), store, at, payload);
    }

    private static String batch(UUID batchId, String... events) {
        return """
                {"batchId":"%s","events":[%s]}
                """.formatted(batchId, String.join(",", events));
    }

    private ResultActions postBatch(String body) throws Exception {
        return mvc.perform(post("/api/v1/events/batch").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void postBatchOk(String... events) throws Exception {
        postBatch(batch(UUID.randomUUID(), events)).andExpect(status().isOk());
    }

    private static String sale(String txn, long amount) {
        return "{\"type\":\"SALE\",\"txnId\":\"%s\",\"amountMinor\":%d}".formatted(txn, amount);
    }

    // --------------------------------------------------------- ingestion

    @Test
    void batchReturnsCountsAndServedByHeader() throws Exception {
        UUID batchId = UUID.randomUUID();
        String e1 = event(sale("T-1", 1000));

        postBatch(batch(batchId, e1, event(sale("T-2", 500))))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Served-By", "test-replica"))
                .andExpect(jsonPath("$.batchId", is(batchId.toString())))
                .andExpect(jsonPath("$.acceptedCount", is(2)))
                .andExpect(jsonPath("$.duplicateCount", is(0)))
                .andExpect(jsonPath("$.parkedCount", is(0)))
                .andExpect(jsonPath("$.instanceId", is("test-replica")));

        // Replaying the identical batch is a no-op.
        postBatch(batch(batchId, e1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.acceptedCount", is(0)))
                .andExpect(jsonPath("$.duplicateCount", is(1)));
    }

    @Test
    void servedByHeaderIsPresentOnEveryResponseIncludingErrors() throws Exception {
        mvc.perform(get("/api/v1/transactions/nope")).andExpect(status().isNotFound())
                .andExpect(header().string("X-Served-By", "test-replica"));
    }

    @Test
    void voidBeforeSaleIsParkedAndShownOnExceptionsUntilSaleArrives() throws Exception {
        postBatch(batch(UUID.randomUUID(),
                event("store-1", "2026-03-10T10:05:00Z", "{\"type\":\"VOID\",\"refTxnId\":\"T-9\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.acceptedCount", is(1)))
                .andExpect(jsonPath("$.parkedCount", is(1)));

        mvc.perform(get("/api/v1/exceptions")).andExpect(status().isOk())
                .andExpect(jsonPath("$.unresolvedParkedReturns", hasSize(1)))
                .andExpect(jsonPath("$.unresolvedParkedReturns[0].refTxnId", is("T-9")))
                .andExpect(jsonPath("$.unresolvedParkedReturns[0].kind", is("VOID")));

        postBatchOk(event(sale("T-9", 5000)));

        mvc.perform(get("/api/v1/exceptions")).andExpect(jsonPath("$.unresolvedParkedReturns", hasSize(0)));
        mvc.perform(get("/api/v1/transactions/T-9")).andExpect(status().isOk())
                .andExpect(jsonPath("$.transaction.status", is("VOIDED")))
                .andExpect(jsonPath("$.history", hasSize(2)))
                .andExpect(jsonPath("$.history[0].type", is("VOID")))
                .andExpect(jsonPath("$.history[1].type", is("SALE")));
    }

    // -------------------------------------------------------- validation

    @Test
    void validationErrorsReturn400ProblemDetails() throws Exception {
        // empty events
        postBatch("{\"batchId\":\"" + UUID.randomUUID() + "\",\"events\":[]}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title", is("Validation failed")))
                .andExpect(jsonPath("$.status", is(400)))
                .andExpect(jsonPath("$.errors[0].field", is("events")));

        // missing batchId
        postBatch("{\"events\":[" + event(sale("T-1", 100)) + "]}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field", is("batchId")));

        // blank storeId inside a nested event
        postBatch(batch(UUID.randomUUID(), event("", "2026-03-10T10:00:00Z", sale("T-1", 100))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field", is("events[0].storeId")));

        // missing payload
        postBatch(batch(UUID.randomUUID(),
                "{\"eventId\":\"" + UUID.randomUUID() + "\",\"storeId\":\"s\",\"terminalId\":\"t\",\"seq\":1,"
                        + "\"occurredAt\":\"2026-03-10T10:00:00Z\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field", is("events[0].payload")));
    }

    @Test
    void domainInvariantViolationsAndMalformedJsonReturn400() throws Exception {
        postBatch(batch(UUID.randomUUID(), event(sale("T-1", 0))))               // amount must be positive
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", startsWith("amountMinor must be positive")));
        postBatch(batch(UUID.randomUUID(), event("{\"type\":\"NOPE\"}")))        // unknown event type
                .andExpect(status().isBadRequest());
        postBatch("{not json").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title", is("Bad request")));
        mvc.perform(post("/api/v1/events/batch").contentType(MediaType.TEXT_PLAIN).content("x"))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void internalDayCloseEventCannotBeInjectedThroughTheBatchEndpoint() throws Exception {
        postBatch(batch(UUID.randomUUID(), event("{\"type\":\"DAY_CLOSE\",\"businessDay\":\"2026-03-10\"}")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", startsWith("DAY_CLOSE is an internal control event")));
    }

    @Test
    void unknownResourcesReturn404AndBadPathValuesReturn400() throws Exception {
        mvc.perform(get("/api/v1/transactions/missing")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.title", is("Not found")));
        mvc.perform(get("/api/v1/gift-cards/missing")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/loyalty/missing")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/stores/none/totals")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/stores/none/days/2026-03-10")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/stores/none/days/not-a-date")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/nothing-here")).andExpect(status().isNotFound());
    }

    // ------------------------------------------------- end-to-end workflows

    @Test
    void dayCloseLateSaleAndAdjustmentsAreVisibleThroughTheApi() throws Exception {
        postBatchOk(event(sale("T-1", 5000)));

        mvc.perform(post("/api/v1/stores/store-1/days/2026-03-10/close")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is("CLOSED")))
                .andExpect(jsonPath("$.totalMinor", is(5000)));
        // closing again is idempotent
        mvc.perform(post("/api/v1/stores/store-1/days/2026-03-10/close")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is("CLOSED")));

        // late sale (business day 03-10, occurred 01:30 on 03-11) arrives after the close
        postBatchOk(event("store-1", "2026-03-11T01:30:00Z", sale("T-2", 3000)));

        mvc.perform(get("/api/v1/stores/store-1/days/2026-03-10")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is("CLOSED")))
                .andExpect(jsonPath("$.totalMinor", is(5000)))
                .andExpect(jsonPath("$.closeHash", org.hamcrest.Matchers.hasLength(64)))
                .andExpect(jsonPath("$.adjustmentsOriginatingFromThisDay", hasSize(1)))
                .andExpect(jsonPath("$.adjustmentsOriginatingFromThisDay[0].deltaMinor", is(3000)))
                .andExpect(jsonPath("$.adjustmentsAppliedToThisDay", hasSize(0)));
        mvc.perform(get("/api/v1/stores/store-1/days/2026-03-11")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status", is("OPEN")))
                .andExpect(jsonPath("$.totalMinor", is(3000)))
                .andExpect(jsonPath("$.closeHash").doesNotExist())
                .andExpect(jsonPath("$.adjustmentsAppliedToThisDay", hasSize(1)))
                .andExpect(jsonPath("$.adjustmentsAppliedToThisDay[0].originDay", is("2026-03-10")));
        mvc.perform(get("/api/v1/stores/store-1/totals")).andExpect(status().isOk())
                .andExpect(jsonPath("$.netTotalMinor", is(8000)))
                .andExpect(jsonPath("$.days", hasSize(2)));
    }

    @Test
    void offlineOverspendIsReportedOnGiftCardAndExceptions() throws Exception {
        postBatchOk(event("hq", "2026-03-10T09:00:00Z", "{\"type\":\"GIFT_CARD_LOAD\",\"cardId\":\"GC-1\",\"amountMinor\":3000}"),
                event("store-x", "2026-03-10T10:00:00Z", "{\"type\":\"GIFT_CARD_REDEEM\",\"cardId\":\"GC-1\",\"amountMinor\":2500,\"mode\":\"OFFLINE\"}"),
                event("store-y", "2026-03-10T10:01:00Z", "{\"type\":\"GIFT_CARD_REDEEM\",\"cardId\":\"GC-1\",\"amountMinor\":2500,\"mode\":\"OFFLINE\"}"),
                event("store-z", "2026-03-10T10:02:00Z", "{\"type\":\"GIFT_CARD_REDEEM\",\"cardId\":\"GC-2\",\"amountMinor\":2600,\"mode\":\"OFFLINE\"}"));

        mvc.perform(get("/api/v1/gift-cards/GC-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceMinor", is(-2000)))
                .andExpect(jsonPath("$.overspendMinor", is(2000)))
                .andExpect(jsonPath("$.status", is("OVERDRAWN")))
                .andExpect(jsonPath("$.offlineCapMinor", is(2500)))
                .andExpect(jsonPath("$.totalShortfallMinor", is(2000)))
                .andExpect(jsonPath("$.redemptions", hasSize(2)))
                .andExpect(jsonPath("$.redemptions[1].shortfallMinor", is(2000)));

        mvc.perform(get("/api/v1/exceptions")).andExpect(status().isOk())
                .andExpect(jsonPath("$.overdrawnGiftCards", hasSize(2)))
                .andExpect(jsonPath("$.overdrawnGiftCards[0].cardId", is("GC-1")))
                .andExpect(jsonPath("$.overdrawnGiftCards[0].totalShortfallMinor", is(2000)))
                .andExpect(jsonPath("$.capExceededOfflineRedemptions", hasSize(1)))
                .andExpect(jsonPath("$.capExceededOfflineRedemptions[0].flag", is("CAP_EXCEEDED_OFFLINE")));
    }

    @Test
    void loyaltyEndpointShowsPnCounterAndPolicy() throws Exception {
        postBatchOk(event("{\"type\":\"LOYALTY_BURN\",\"customerId\":\"c1\",\"points\":300}"),
                event("{\"type\":\"LOYALTY_EARN\",\"customerId\":\"c1\",\"points\":500}"),
                event("{\"type\":\"LOYALTY_BURN\",\"customerId\":\"c1\",\"points\":300}"));
        mvc.perform(get("/api/v1/loyalty/c1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.pTotal", is(500)))
                .andExpect(jsonPath("$.nTotal", is(600)))
                .andExpect(jsonPath("$.netBalance", is(-100)))
                .andExpect(jsonPath("$.policyStatus", is("FROZEN_NEGATIVE")));
    }

    @Test
    void snapshotAndRebuildEndpointsReturnMatchingHashes() throws Exception {
        postBatchOk(event(sale("T-1", 5000)), event(sale("T-2", 700)));
        mvc.perform(post("/api/v1/admin/snapshots")).andExpect(status().isOk())
                .andExpect(jsonPath("$.stateHash", org.hamcrest.Matchers.hasLength(64)))
                .andExpect(jsonPath("$.asOfGlobalPos", is(2)));
        postBatchOk(event("{\"type\":\"VOID\",\"refTxnId\":\"T-2\"}"));

        mvc.perform(post("/api/v1/admin/rebuild")).andExpect(status().isOk())
                .andExpect(jsonPath("$.matched", is(true)))
                .andExpect(jsonPath("$.eventsReplayed", is(3)));
        mvc.perform(post("/api/v1/admin/rebuild").param("useSnapshot", "true")).andExpect(status().isOk())
                .andExpect(jsonPath("$.matched", is(true)))
                .andExpect(jsonPath("$.eventsReplayed", is(1)));
    }

    @Test
    void actuatorHealthIsUp() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status", is("UP")));
    }
}
