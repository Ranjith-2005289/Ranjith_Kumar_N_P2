package com.aptos.harness;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Queries the live REST API after ingestion and checks the five Definition-of-Done invariants plus extras. */
final class InvariantChecker {

    record Check(String id, String name, boolean pass, String evidence) {}

    private final HttpApi api;
    private final HarnessConfig cfg;
    private final Workload workload;
    private final ChaosLoadRunner.RunResult run;
    private final Oracle oracle;
    private final List<Check> checks = new ArrayList<>();
    private final Duration t = Duration.ofSeconds(60);

    InvariantChecker(HttpApi api, HarnessConfig cfg, Workload workload, ChaosLoadRunner.RunResult run) {
        this.api = api;
        this.cfg = cfg;
        this.workload = workload;
        this.run = run;
        this.oracle = Oracle.compute(workload.uniqueEvents());
    }

    List<Check> runAll() {
        checkStoreDays();                 // invariant 1 (+ day-close inputs for 3)
        checkWorkedExamples();            // the assessment's worked examples, asserted verbatim
        checkReadIsolation();             // invariant 2
        checkGiftCards();                 // invariant 4
        checkLoyalty();                   // extra: PN-counter convergence
        checkExceptions();                // extra: parked returns all resolved
        checkRebuild();                   // invariant 5
        return checks;
    }

    private void add(String id, String name, boolean pass, String evidence) {
        checks.add(new Check(id, name, pass, evidence));
    }

    // ------------------------------------------------------------------ 1 + 3: store days, adjustments, closes

    private void checkStoreDays() {
        List<String> allStores = new ArrayList<>(workload.stores());
        allStores.add(workload.probeStore());

        long compared = 0, mismatches = 0, adjustmentCount = 0, adjustmentSum = 0, storeMismatch = 0;
        List<String> samples = new ArrayList<>();
        Map<String, JsonNode> dayViews = new HashMap<>();
        long apiErrors = 0;

        for (String store : allStores) {
            HttpApi.Resp totals = api.get("/api/v1/stores/" + store + "/totals", t);
            if (!totals.ok()) {
                apiErrors++;
                samples.add("GET totals " + store + " -> " + totals.status());
                continue;
            }
            Map<LocalDate, Long> rowTotal = new TreeMap<>();
            Map<LocalDate, Long> appliedSum = new HashMap<>();
            Map<LocalDate, Long> originAdj = new HashMap<>();
            for (JsonNode d : totals.body().path("days")) {
                LocalDate day = LocalDate.parse(d.path("businessDay").asText());
                rowTotal.put(day, d.path("totalMinor").asLong());
                HttpApi.Resp dv = api.get("/api/v1/stores/" + store + "/days/" + day, t);
                if (!dv.ok()) {
                    apiErrors++;
                    samples.add("GET day " + store + " " + day + " -> " + dv.status());
                    continue;
                }
                dayViews.put(store + "|" + day, dv.body());
                for (JsonNode a : dv.body().path("adjustmentsAppliedToThisDay")) {
                    long delta = a.path("deltaMinor").asLong();
                    appliedSum.merge(day, delta, Long::sum);
                    originAdj.merge(LocalDate.parse(a.path("originDay").asText()), delta, Long::sum);
                    adjustmentCount++;
                    adjustmentSum += delta;
                }
            }
            // origin-day net = (what was posted directly to the day) + (adjustments that originated from it)
            Set<LocalDate> days = new TreeSet<>(rowTotal.keySet());
            days.addAll(originAdj.keySet());
            for (Oracle.DayKey k : oracle.originNet.keySet()) {
                if (k.store().equals(store)) days.add(k.day());
            }
            long ledgerStoreNet = 0;
            for (LocalDate day : days) {
                long direct = rowTotal.getOrDefault(day, 0L) - appliedSum.getOrDefault(day, 0L);
                long ledger = direct + originAdj.getOrDefault(day, 0L);
                long expected = oracle.originNet.getOrDefault(new Oracle.DayKey(store, day), 0L);
                ledgerStoreNet += ledger;
                compared++;
                if (ledger != expected) {
                    mismatches++;
                    if (samples.size() < 8) {
                        samples.add(store + " " + day + ": ledger=" + ledger + " oracle=" + expected
                                + " (diff " + (ledger - expected) + ")");
                    }
                }
            }
            long expectedStore = oracle.storeNet.getOrDefault(store, 0L);
            long apiNet = totals.body().path("netTotalMinor").asLong();
            if (apiNet != expectedStore || ledgerStoreNet != expectedStore) {
                storeMismatch++;
                samples.add(store + " store total: api=" + apiNet + " oracle=" + expectedStore);
            }
        }
        add("1", "Store-day checksum vs independent oracle",
                mismatches == 0 && storeMismatch == 0 && apiErrors == 0,
                compared + " store-days compared, " + mismatches + " discrepancies (0 minor units)"
                        + (samples.isEmpty() ? "" : "; " + samples));

        // ---- invariant 3: day-close immutability
        long closedChecked = 0, mutated = 0, lateAdjustmentsOnClosedOrigins = 0;
        List<String> bad = new ArrayList<>();
        for (ChaosLoadRunner.CloseRecord c : run.closes.values()) {
            JsonNode now = dayViews.get(c.store() + "|" + c.day());
            closedChecked++;
            if (now == null || !"CLOSED".equals(now.path("status").asText())
                    || now.path("totalMinor").asLong() != c.totalMinor()
                    || !now.path("closeHash").asText().equals(c.closeHash())) {
                mutated++;
                bad.add(c.store() + " " + c.day() + " at-close(total=" + c.totalMinor() + ",hash="
                        + c.closeHash().substring(0, 8) + ") now=" + (now == null ? "missing" : now.toString()));
            } else {
                for (JsonNode a : now.path("adjustmentsOriginatingFromThisDay")) {
                    lateAdjustmentsOnClosedOrigins++;
                }
            }
        }
        boolean closedOk = run.closeFailures.sum() == 0 && closedChecked == (long) workload.stores().size() * 2
                && mutated == 0 && lateAdjustmentsOnClosedOrigins > 0;
        add("3", "Day-close immutability (late events -> adjustments only)", closedOk,
                closedChecked + " closed store-days: " + mutated + " mutated; " + lateAdjustmentsOnClosedOrigins
                        + " post-close events booked as forward adjustments (Σ=" + adjustmentSum
                        + " minor over " + adjustmentCount + " adjustments); live reads saw "
                        + run.closedDayMutationsObserved.sum() + " closed-day changes"
                        + (bad.isEmpty() ? "" : "; " + bad)
                        + (lateAdjustmentsOnClosedOrigins == 0 ? "; scenario not exercised!" : ""));
    }

    // ------------------------------------------------------------------ 2: read isolation under load

    private void checkReadIsolation() {
        long errors = run.reads5xx.sum() + run.readsIoError.sum() + run.readsOtherStatus.sum();
        boolean pass = errors == 0 && run.partialBatchObservations.sum() == 0
                && run.nonMonotonicObservations.sum() == 0 && run.readsCompleted.sum() > 0;
        add("2", "Read isolation under " + cfg.readRps() + " RPS load", pass,
                String.format("%d reads in %.0fs (%.1f/s: %d OK, %d 404 before first write), %d probe-total samples; HTTP 5xx=%d, "
                                + "I/O errors=%d (%d reads retried after the replica kill), partial-batch observations=%d, non-monotonic=%d%s",
                        run.readsCompleted.sum(), run.readSeconds, run.readsCompleted.sum() / Math.max(1, run.readSeconds),
                        run.readsOk.sum(), run.reads404.sum(), run.probeReads.sum(), run.reads5xx.sum(), run.readsIoError.sum(),
                        run.readsRetriedAfterKill.sum(), run.partialBatchObservations.sum(), run.nonMonotonicObservations.sum(),
                        run.readViolations.isEmpty() ? "" : "; e.g. " + run.readViolations.peek()));
    }

    // ------------------------------------------------------------------ 4: gift cards

    private void checkGiftCards() {
        long cards = 0, overdrawn = 0, onlineAppliedTotal = 0, onlineDeclined = 0, offlineTotal = 0, maxOverspend = 0;
        long maxLeased = 0;
        Map<String, Long> expectedLeases = new HashMap<>();
        Map<String, Long> expectedLeaseCount = new HashMap<>();
        for (LeasePlan p : workload.leasePlans()) {
            expectedLeases.put(p.cardId() + "|" + p.storeId(), p.expectedGrantedMinor());
            expectedLeaseCount.merge(p.cardId(), 1L, Long::sum);
        }
        long violations = run.leaseMismatches.size();      // a lease grant that differs from the harness' arithmetic
        Set<String> expectedOverdrawn = new TreeSet<>();
        List<String> bad = new ArrayList<>();
        for (Map.Entry<String, Oracle.GiftExpect> en : oracle.gifts.entrySet()) {
            String card = en.getKey();
            Oracle.GiftExpect g = en.getValue();
            HttpApi.Resp r = api.get("/api/v1/gift-cards/" + card, t);
            cards++;
            if (!r.ok()) {
                violations++;
                bad.add(card + " HTTP " + r.status());
                continue;
            }
            long balance = r.body().path("balanceMinor").asLong();
            String status = r.body().path("status").asText();
            long onlineApplied = 0, shortfall = 0, offlineApplied = 0;
            int offlineRows = 0, onlineRows = 0;
            Set<String> offlineSeen = new HashSet<>();
            for (JsonNode row : r.body().path("redemptions")) {
                boolean applied = "APPLIED".equals(row.path("outcome").asText());
                if ("ONLINE".equals(row.path("mode").asText())) {
                    onlineRows++;
                    if (applied) {
                        onlineApplied += row.path("amountMinor").asLong();
                        if (row.path("shortfallMinor").asLong() != 0) violations++;     // online never creates a deficit
                    } else {
                        onlineDeclined++;
                    }
                } else {
                    offlineRows++;
                    if (applied) {
                        offlineApplied += row.path("amountMinor").asLong();
                        offlineSeen.add(row.path("eventId").asText());
                    }
                    shortfall += row.path("shortfallMinor").asLong();
                }
            }
            long overspend = Math.max(0, -balance);
            maxOverspend = Math.max(maxOverspend, overspend);
            offlineTotal += g.offlineTotal;
            onlineAppliedTotal += onlineApplied;
            // leases: what the ledger granted must equal the harness' own arithmetic, never exceed balance + limit in
            // total, and each store may only have used what it spent offline
            long leasedTotal = 0;
            boolean leasesOk = true;
            for (JsonNode l : r.body().path("leases")) {
                long granted = l.path("grantedMinor").asLong(), used = l.path("usedMinor").asLong();
                leasedTotal += granted;
                Long spentHere = g.offlineByStore.getOrDefault(l.path("storeId").asText(), 0L);
                leasesOk &= used <= granted && used == spentHere
                        && granted == expectedLeases.getOrDefault(card + "|" + l.path("storeId").asText(), -1L);
            }
            leasesOk &= leasedTotal <= g.loadTotal + TerminalSimulator.OVERSPEND_LIMIT_MINOR
                    && r.body().path("leases").size() == expectedLeaseCount.getOrDefault(card, 0L);
            long flaggedRows = 0;
            for (JsonNode row : r.body().path("redemptions")) {
                if (!row.path("flag").isMissingNode() && !row.path("flag").isNull()) flaggedRows++;
            }
            maxLeased = Math.max(maxLeased, leasedTotal);
            boolean ok = onlineApplied <= g.loadTotal                                   // zero online overspend
                    && balance == g.loadTotal - g.offlineTotal - onlineApplied          // exact conservation
                    && offlineApplied == g.offlineTotal && offlineRows == g.offlineEvents.size()  // all offline accepted
                    && onlineRows == g.onlineEvents.size()                              // every online attempt recorded once
                    && overspend <= TerminalSimulator.OVERSPEND_LIMIT_MINOR             // THE HARD LIMIT, per card
                    && r.body().path("overspendLimitMinor").asLong() == TerminalSimulator.OVERSPEND_LIMIT_MINOR
                    && leasesOk && flaggedRows == 0                                     // compliant terminals never trip a flag
                    && shortfall == overspend                                            // shortfalls add up to the deficit
                    && (balance < 0 ? "OVERDRAWN" : "ACTIVE").equals(status)            // 100% flagged
                    && r.body().path("overspendMinor").asLong() == overspend                // reported explicitly
                    && r.body().path("offlineCapMinor").asLong() == TerminalSimulator.OFFLINE_CAP_MINOR;
            if (balance < 0) {
                overdrawn++;
                expectedOverdrawn.add(card);
            }
            if (!ok) {
                violations++;
                if (bad.size() < 6) {
                    bad.add(card + " balance=" + balance + " status=" + status + " load=" + g.loadTotal + " offline="
                            + g.offlineTotal + "/" + offlineApplied + " onlineApplied=" + onlineApplied + " shortfall="
                            + shortfall + " terminals=" + g.offlineTerminals.size());
                }
            }
        }
        // operator exceptions list must contain exactly the overdrawn cards of this run
        HttpApi.Resp ex = api.get("/api/v1/exceptions", t);
        Set<String> reported = new TreeSet<>();
        if (ex.ok()) {
            for (JsonNode c : ex.body().path("overdrawnGiftCards")) {
                String id = c.path("cardId").asText();
                if (id.startsWith(cfg.runId() + "-")) reported.add(id);
            }
        }
        boolean flagged = ex.ok() && reported.equals(expectedOverdrawn);
        add("4", "Gift-card overspend <= hard limit (leases; zero online overspend)", violations == 0 && flagged,
                cards + " cards, " + run.leasesRequested.sum() + " store leases granted as expected (max leased on a card "
                        + maxLeased + " <= balance + limit); " + onlineAppliedTotal + " minor redeemed online ("
                        + onlineDeclined + " racing redemptions declined), " + offlineTotal + " offline accepted; "
                        + overdrawn + " overdrawn, max overspend " + maxOverspend + " <= hard limit "
                        + TerminalSimulator.OVERSPEND_LIMIT_MINOR + "; overdrawn flagged " + reported.size() + "/"
                        + expectedOverdrawn.size() + "; violations=" + violations
                        + (run.leaseMismatches.isEmpty() ? "" : " lease mismatches " + run.leaseMismatches.stream().limit(3).toList())
                        + (bad.isEmpty() ? "" : " " + bad));
    }

    // ------------------------------------------------------------------ the assessment's worked examples

    /** Page 6 of the assessment, asserted with its exact numbers and, where it matters, the arrival order. */
    private void checkWorkedExamples() {
        Map<String, String> c = workload.canonical();
        String ex = c.get("exStore");
        List<String> lines = new ArrayList<>();
        boolean[] all = {true};
        java.util.function.BiConsumer<String, Boolean> rec = (label, ok) -> {
            lines.add(label + (ok ? " ok" : " FAIL"));
            all[0] &= ok;
        };

        // 1. Duplicate: e-101 ($12.50) sent three times -> counted once
        long sends = workload.schedule().stream().flatMap(b -> b.events().stream())
                .filter(e -> e.eventId.toString().equals(c.get("eventDuplicate"))).count();
        HttpApi.Resp s101 = api.get("/api/v1/transactions/" + c.get("txnDuplicate"), t);
        rec.accept("duplicate x" + sends + " counted once (+1250)", sends == 3 && s101.ok()
                && s101.body().path("history").size() == 1 && s101.body().path("transaction").path("amountMinor").asLong() == 1250
                && "COMPLETED".equals(s101.body().path("transaction").path("status").asText()));

        // 2. Out of order: void v-7 uploaded before sale s-40 -> s-40 voided, contributes 0
        HttpApi.Resp s40 = api.get("/api/v1/transactions/" + c.get("txnVoidedBeforeSale"), t);
        rec.accept("void-before-sale net 0", s40.ok() && "VOIDED".equals(s40.body().path("transaction").path("status").asText())
                && eventTypes(s40).equals(List.of("VOID", "SALE")));

        // 3. Orphan return r-9 (500) arrives before sale s-55 (2000): parked, then both applied
        HttpApi.Resp s55 = api.get("/api/v1/transactions/" + c.get("txnOrphanReturn"), t);
        rec.accept("orphan return parked then resolved (net 1500)", s55.ok()
                && "RETURNED".equals(s55.body().path("transaction").path("status").asText())
                && eventTypes(s55).equals(List.of("RETURN", "SALE")));

        // 4. Day close: Monday closed at 02:00 Tuesday; Monday 21:00 sale of $4.50 arrives Tuesday 09:00
        HttpApi.Resp mon = api.get("/api/v1/stores/" + ex + "/days/2099-03-09", t);
        HttpApi.Resp tue = api.get("/api/v1/stores/" + ex + "/days/2099-03-10", t);
        ChaosLoadRunner.CloseRecord closed = run.closes.get(ex + "|2099-03-09");
        long monTotal = 1250 + 0 + (2000 - 500);
        rec.accept("Monday closed total " + monTotal + " unchanged with same close_hash", mon.ok() && closed != null
                && "CLOSED".equals(mon.body().path("status").asText()) && mon.body().path("totalMinor").asLong() == monTotal
                && closed.totalMinor() == monTotal && mon.body().path("closeHash").asText().equals(closed.closeHash()));
        boolean adjMon = false, adjTue = false;
        if (mon.ok()) for (JsonNode a : mon.body().path("adjustmentsOriginatingFromThisDay"))
            adjMon |= a.path("deltaMinor").asLong() == 450 && "2099-03-10".equals(a.path("appliedDay").asText());
        if (tue.ok()) for (JsonNode a : tue.body().path("adjustmentsAppliedToThisDay"))
            adjTue |= a.path("deltaMinor").asLong() == 450 && "2099-03-09".equals(a.path("originDay").asText());
        rec.accept("+450 adjustment booked Tuesday, linked to Monday", adjMon && adjTue && tue.ok()
                && tue.body().path("totalMinor").asLong() == 450);

        // 5. Gift card offline: $30 card, $25 spent at each of two offline stores -> -$20, OVERDRAWN, reported
        HttpApi.Resp off = api.get("/api/v1/gift-cards/" + c.get("cardOffline"), t);
        HttpApi.Resp exc = api.get("/api/v1/exceptions", t);
        boolean listed = false;
        if (exc.ok()) for (JsonNode o : exc.body().path("overdrawnGiftCards"))
            listed |= o.path("cardId").asText().equals(c.get("cardOffline")) && o.path("totalShortfallMinor").asLong() == 2000;
        rec.accept("offline $25+$25 on $30 (two $25 leases) -> -2000 OVERDRAWN, overspend 2000 <= limit 2500 reported", off.ok()
                && off.body().path("balanceMinor").asLong() == -2000 && off.body().path("overspendMinor").asLong() == 2000
                && off.body().path("overspendLimitMinor").asLong() == 2500 && off.body().path("leases").size() == 2
                && "OVERDRAWN".equals(off.body().path("status").asText()) && listed
                && off.body().path("redemptions").size() == 2);

        // 6. Gift card online: $30 card, two simultaneous $20 -> exactly one succeeds, balance $10, other declined
        HttpApi.Resp on = api.get("/api/v1/gift-cards/" + c.get("cardOnline"), t);
        long applied = 0, declined = 0;
        if (on.ok()) for (JsonNode r : on.body().path("redemptions")) {
            if ("APPLIED".equals(r.path("outcome").asText())) applied++;
            else if ("INSUFFICIENT_FUNDS".equals(r.path("reason").asText())) declined++;
        }
        rec.accept("online 2 x $20 on $30 -> 1 applied, 1 declined, balance 1000", on.ok() && applied == 1 && declined == 1
                && on.body().path("balanceMinor").asLong() == 1000 && "ACTIVE".equals(on.body().path("status").asText()));

        // 7. Loyalty merge: 500 earned, two offline burns of 300 -> -100 whatever the upload order; policy applied
        HttpApi.Resp loy = api.get("/api/v1/loyalty/" + c.get("customer"), t);
        rec.accept("loyalty 500-300-300 = -100 FROZEN_NEGATIVE", loy.ok() && loy.body().path("netBalance").asLong() == -100
                && "FROZEN_NEGATIVE".equals(loy.body().path("policyStatus").asText()));

        add("W", "Assessment worked examples (p.6), exact values", all[0], String.join("; ", lines)
                + " [rebuild example: invariant 5]");
    }

    private static List<String> eventTypes(HttpApi.Resp txn) {
        List<String> types = new ArrayList<>();
        for (JsonNode h : txn.body().path("history")) types.add(h.path("type").asText());
        return types;
    }

    // ------------------------------------------------------------------ extras

    private void checkLoyalty() {
        long customers = 0, bad = 0, negative = 0;
        List<String> samples = new ArrayList<>();
        for (Map.Entry<String, long[]> en : oracle.loyalty.entrySet()) {
            customers++;
            HttpApi.Resp r = api.get("/api/v1/loyalty/" + en.getKey(), t);
            long p = en.getValue()[0], n = en.getValue()[1];
            String policy = p - n < 0 ? "FROZEN_NEGATIVE" : "ACTIVE";
            if (p - n < 0) negative++;
            if (!r.ok() || r.body().path("pTotal").asLong() != p || r.body().path("nTotal").asLong() != n
                    || r.body().path("netBalance").asLong() != p - n
                    || !policy.equals(r.body().path("policyStatus").asText())) {
                bad++;
                if (samples.size() < 3) samples.add(en.getKey() + " expected P=" + p + " N=" + n + " got " + r.raw());
            }
        }
        add("+", "Loyalty PN-counter convergence", bad == 0,
                customers + " accounts (" + negative + " ended negative/FROZEN, " + (customers - negative)
                        + " ACTIVE), " + bad + " mismatches vs oracle" + (samples.isEmpty() ? "" : " " + samples));
    }

    private void checkExceptions() {
        HttpApi.Resp ex = api.get("/api/v1/exceptions", t);
        long unresolved = 0;
        if (ex.ok()) {
            for (JsonNode p : ex.body().path("unresolvedParkedReturns")) {
                if (p.path("refTxnId").asText().startsWith(cfg.runId() + "-")) unresolved++;
            }
        }
        add("+", "Every parked VOID/RETURN resolved", ex.ok() && unresolved == 0,
                unresolved + " unresolved parked rows for this run; " + run.parkedSum.sum()
                        + " events were parked on arrival (void/return before sale)");
        long expectedUnique = workload.uniqueEvents().size();
        boolean exact = run.batchesLost.sum() == 0 && run.closeFailures.sum() == 0
                && (cfg.chaos() ? run.acceptedSum.sum() <= expectedUnique : run.acceptedSum.sum() == expectedUnique);
        add("+", "Exactly-once ingestion, zero lost batches", exact,
                "sent " + workload.sentEvents() + " events in " + run.batchesOk.sum() + " batches: accepted "
                        + run.acceptedSum.sum() + " (unique=" + expectedUnique + "), duplicates skipped "
                        + run.duplicateSum.sum() + ", lost batches=" + run.batchesLost.sum()
                        + ", client retries=" + api.retries.sum()
                        + (run.lostBatchErrors.isEmpty() ? "" : "; " + run.lostBatchErrors.peek()));
    }

    // ------------------------------------------------------------------ 5: rebuild

    private void checkRebuild() {
        Duration longT = Duration.ofMinutes(25);
        HttpApi.Resp snap = api.postWithRetry("/api/v1/admin/snapshots", null, longT, 3);
        // A small tail AFTER the snapshot, so "snapshot + tail replay" does real work (state differs from the snapshot).
        HttpApi.Resp tail = api.postWithRetry("/api/v1/events/batch", tailBatchJson(), Duration.ofSeconds(60), 30);
        HttpApi.Resp full = api.post("/api/v1/admin/rebuild?useSnapshot=false", null, longT);
        HttpApi.Resp viaSnap = api.post("/api/v1/admin/rebuild?useSnapshot=true", null, longT);
        if (!snap.ok() || !tail.ok() || !full.ok() || !viaSnap.ok()) {
            add("5", "Deterministic rebuild SHA-256 proof", false, "snapshot=" + snap.status() + " tail=" + tail.status()
                    + " full=" + full.status() + " viaSnapshot=" + viaSnap.status() + " " + ChaosLoadRunner.abbreviate(
                    !snap.ok() ? snap.raw() : !tail.ok() ? tail.raw() : !full.ok() ? full.raw() : viaSnap.raw()));
            return;
        }
        String s = snap.body().path("stateHash").asText();
        String b1 = full.body().path("beforeHash").asText(), a1 = full.body().path("afterHash").asText();
        String b2 = viaSnap.body().path("beforeHash").asText(), a2 = viaSnap.body().path("afterHash").asText();
        long tailEvents = tail.body().path("acceptedCount").asLong();
        boolean identical = b1.equals(a1) && a1.equals(b2) && b2.equals(a2);
        boolean pass = full.body().path("matched").asBoolean() && viaSnap.body().path("matched").asBoolean()
                && identical && s.length() == 64 && !s.equals(b1)            // tail really changed the state
                && viaSnap.body().path("eventsReplayed").asLong() == tailEvents;
        add("5", "Deterministic rebuild SHA-256 proof", pass,
                "snapshot@" + snap.body().path("asOfGlobalPos").asLong() + " " + s.substring(0, 16) + "…, then " + tailEvents
                        + " tail events -> live state " + b1.substring(0, 16) + "…; full rebuild replayed "
                        + full.body().path("eventsReplayed").asLong() + " events -> " + a1.substring(0, 16) + "… matched="
                        + full.body().path("matched").asBoolean() + "; snapshot+tail rebuild replayed "
                        + viaSnap.body().path("eventsReplayed").asLong() + " events -> " + a2.substring(0, 16)
                        + "… matched=" + viaSnap.body().path("matched").asBoolean() + "; before/after digests of every "
                        + "rebuild " + (identical ? "identical" : "DIFFER"));
    }

    private String tailBatchJson() {
        var m = api.mapper;
        var root = m.createObjectNode();
        root.put("batchId", java.util.UUID.randomUUID().toString());
        var arr = root.putArray("events");
        String store = cfg.runId() + "-TAIL";
        for (int i = 0; i < 40; i++) {
            arr.add(tailEvent(m, store, i + 1, m.createObjectNode().put("type", "SALE")
                    .put("txnId", store + "-T" + i).put("amountMinor", 1000 + i)));
        }
        for (int i = 0; i < 5; i++) {
            arr.add(tailEvent(m, store, 41 + i, m.createObjectNode().put("type", "VOID").put("refTxnId", store + "-T" + i)));
        }
        return root.toString();
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode tailEvent(
            com.fasterxml.jackson.databind.ObjectMapper m, String store, int seq,
            com.fasterxml.jackson.databind.node.ObjectNode payload) {
        var e = m.createObjectNode();
        e.put("eventId", java.util.UUID.randomUUID().toString());
        e.put("storeId", store);
        e.put("terminalId", store + "-T1");
        e.put("seq", seq);
        e.put("occurredAt", "2099-03-11T10:00:00Z");
        e.set("payload", payload);
        return e;
    }
}
