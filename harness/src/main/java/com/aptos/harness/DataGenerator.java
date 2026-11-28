package com.aptos.harness;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * Builds the Definition-of-Done dataset. {@code totalEvents} is the number of events SENT (incl. exact duplicates):
 * 100,000 sent = 88,000 unique + 12,000 (12%) exact re-sends. Deterministic for a given (seed, runId).
 */
final class DataGenerator {

    static final Instant WINDOW_START = Instant.parse("2099-03-09T12:00:00Z");
    static final Instant WINDOW_END = WINDOW_START.plus(Duration.ofHours(48));
    static final Instant STRESS_TIME = Instant.parse("2099-03-10T12:00:00Z");
    static final int STORES = 8;
    static final int TERMINALS_PER_STORE = 5;
    static final int OUTAGES = 20;
    static final int PROBE_GROUP_EVENTS = 20;
    static final int PROBE_SALE_MINOR = 50;

    private final HarnessConfig cfg;
    private final Random rng;
    private final TerminalSimulator sim = new TerminalSimulator();
    private long idCounter;
    private long batchCounter;

    DataGenerator(HarnessConfig cfg) {
        this.cfg = cfg;
        this.rng = new Random(cfg.seed());
    }

    private UUID eventId() {
        return UUID.nameUUIDFromBytes((cfg.runId() + "#e" + idCounter++).getBytes(StandardCharsets.UTF_8));
    }

    private UUID batchId() {
        return UUID.nameUUIDFromBytes((cfg.runId() + "#b" + batchCounter++).getBytes(StandardCharsets.UTF_8));
    }

    private Instant uniform(Instant from, Instant to) {
        long span = Duration.between(from, to).toSeconds();
        return from.plusSeconds((long) (rng.nextDouble() * span));
    }

    private record Outage(String store, Instant start, Instant end) {}

    Workload generate() {
        final int total = cfg.totalEvents();
        final int dupTarget = (int) Math.round(total * cfg.dupRate());
        final int uniqueTarget = total - dupTarget;
        final int orphanN = (int) Math.round(total * 0.03);
        final int normalReturnN = (int) Math.round(total * 0.01);
        final int voidN = (int) Math.round(total * 0.04);
        final int voidBefore = voidN / 2;
        final int probeGroups = Math.max(2, (int) Math.round(total / 500.0));
        final int cards = Math.max(4, Math.min(40, total / 2500));
        final int customers = Math.max(10, total / 500);

        List<String> stores = new ArrayList<>();
        for (int s = 1; s <= STORES; s++) {
            String store = cfg.runId() + "-S" + s;
            stores.add(store);
            for (int t = 1; t <= TERMINALS_PER_STORE; t++) {
                sim.addTerminal(store + "-T" + t, store);
            }
        }
        String probeStore = cfg.runId() + "-PROBE";
        String probeTerminal = probeStore + "-T1";
        sim.addTerminal(probeTerminal, probeStore);
        String exStore = cfg.runId() + "-EX";               // the assessment's worked examples, verbatim
        sim.addTerminal(exStore + "-T1", exStore);
        sim.addTerminal(exStore + "-T2", exStore);

        // ---- store outages (large delayed offline batches)
        List<Outage> outages = new ArrayList<>();
        for (int i = 0; i < OUTAGES; i++) {
            String store = stores.get(rng.nextInt(STORES));
            Instant start = uniform(WINDOW_START.plus(Duration.ofHours(1)), WINDOW_END.minus(Duration.ofHours(8)));
            outages.add(new Outage(store, start, start.plus(Duration.ofMinutes(120 + rng.nextInt(240)))));
        }

        // ---- gift-card double-spend scenario (cap enforced locally by terminals)
        List<SimEvent> giftEvents = new ArrayList<>();
        List<LeasePlan> leasePlans = new ArrayList<>();
        for (int c = 0; c < cards; c++) {
            String card = cfg.runId() + "-GC" + c;
            long load = new long[] {3000, 3500, 4000, 5000}[rng.nextInt(4)];
            if (c <= 1) {                                    // the PDF's two $30 cards, exactly
                giftEvents.add(giftLoad(stores.get(c), card, 3000, Instant.parse("2099-03-10T06:00:00Z").plusSeconds(c)));
                long leased = 0;
                for (int k = 0; k < 2 && c == 0; k++) {      // stores X and Y lease $25 each out of the $30 + $25 pool
                    leased = planLease(leasePlans, card, stores.get(k), stores.get(k) + "-T1", 3000, leased);
                }
                for (int k = 0; k < 2; k++) {
                    SimEvent e;
                    if (c == 0) {                            // offline: customer spends $25 at store X and $25 at store Y
                        String store = stores.get(k);
                        e = SimEvent.giftRedeem(eventId(), store, store + "-T1",
                                Instant.parse("2099-03-10T09:00:00Z").plusSeconds(30L * k), card, 2500, "OFFLINE");
                        if (!sim.record(e)) {
                            throw new IllegalStateException("canonical offline redemption refused by the local cap");
                        }
                    } else {                                 // online: two $20 redemptions at the same time
                        String store = stores.get(2 + k);
                        e = SimEvent.giftRedeem(eventId(), store, store + "-T1",
                                Instant.parse("2099-03-10T12:00:00Z"), card, 2000, "ONLINE");
                        sim.record(e);
                    }
                    giftEvents.add(e);
                }
                continue;
            }
            String hq = stores.get(rng.nextInt(STORES));
            giftEvents.add(giftLoad(hq, card, load, Instant.parse("2099-03-10T06:00:00Z").plusSeconds(c)));

            int offlineStores = 2 + rng.nextInt(4);
            List<String> shuffled = new ArrayList<>(stores);
            Collections.shuffle(shuffled, rng);
            long leasedTotal = 0;
            for (String store : shuffled.subList(0, offlineStores)) {
                String term = store + "-T" + (1 + rng.nextInt(TERMINALS_PER_STORE));
                leasedTotal = planLease(leasePlans, card, store, term, load, leasedTotal);   // lease BEFORE going offline
                int attempts = 1 + rng.nextInt(3);
                for (int a = 0; a < attempts; a++) {
                    long amt = 500 + 100L * rng.nextInt(21);
                    Instant at = uniform(Instant.parse("2099-03-10T07:00:00Z"), Instant.parse("2099-03-10T11:50:00Z"));
                    SimEvent e = SimEvent.giftRedeem(eventId(), store, term, at, card, amt, "OFFLINE");
                    if (sim.record(e)) {
                        giftEvents.add(e);
                    }
                }
            }
            int online = 3 + rng.nextInt(4);
            for (int o = 0; o < online; o++) {
                String store = stores.get(rng.nextInt(STORES));
                String term = store + "-T" + (1 + rng.nextInt(TERMINALS_PER_STORE));
                long amt = 1000 + 100L * rng.nextInt(13);
                SimEvent e = SimEvent.giftRedeem(eventId(), store, term, Instant.parse("2099-03-10T12:00:00Z")
                        .plusSeconds(rng.nextInt(60)), card, amt, "ONLINE");
                sim.record(e);
                giftEvents.add(e);
            }
        }

        // ---- loyalty convergence scenario
        List<SimEvent> loyaltyEvents = new ArrayList<>();
        for (int c = 0; c < customers; c++) {
            String customer = cfg.runId() + "-CUST" + c;
            if (c == 0) {                                    // PDF: balance 500, store X burns 300, store Y burns 300
                long[] pts = {500, 300, 300};
                for (int i = 0; i < 3; i++) {
                    String store = stores.get(i);
                    loyaltyEvents.add(SimEvent.loyalty(eventId(), store, store + "-T1",
                            uniform(WINDOW_START, WINDOW_END), customer, pts[i], i == 0));
                }
                continue;
            }
            List<String> homeStores = new ArrayList<>(stores);
            Collections.shuffle(homeStores, rng);
            homeStores = homeStores.subList(0, 2 + rng.nextInt(2));
            int n = 8 + rng.nextInt(5);
            for (int i = 0; i < n; i++) {
                String store = homeStores.get(rng.nextInt(homeStores.size()));
                String term = store + "-T" + (1 + rng.nextInt(TERMINALS_PER_STORE));
                boolean earn = rng.nextInt(100) < 48;
                long pts = earn ? 100 + 50L * rng.nextInt(19) : 100 + 50L * rng.nextInt(15);
                SimEvent e = SimEvent.loyalty(eventId(), store, term, uniform(WINDOW_START, WINDOW_END), customer, pts, earn);
                loyaltyEvents.add(e);
            }
        }

        // ---- atomic probe groups: 20 sales x 50 minor, same business day, one batch
        List<List<SimEvent>> probeGroupList = new ArrayList<>();
        Instant b1 = Instant.parse("2099-03-10T02:00:00Z");
        Instant b2 = Instant.parse("2099-03-11T02:00:00Z");
        for (int g = 0; g < probeGroups; g++) {
            Instant t = uniform(WINDOW_START, WINDOW_END.minus(Duration.ofMinutes(15)));
            if (t.isBefore(b1) && t.plus(Duration.ofMinutes(10)).isAfter(b1)) t = b1;
            if (t.isBefore(b2) && t.plus(Duration.ofMinutes(10)).isAfter(b2)) t = b2;
            List<SimEvent> grp = new ArrayList<>();
            for (int i = 0; i < PROBE_GROUP_EVENTS; i++) {
                SimEvent e = SimEvent.sale(eventId(), probeStore, probeTerminal, t.plusSeconds(10L * i),
                        cfg.runId() + "-PRB" + g + "x" + i, PROBE_SALE_MINOR, SimEvent.Stream.PROBE);
                sim.record(e);
                grp.add(e);
            }
            Instant arrive = t.plusSeconds(300 + rng.nextInt(120));
            grp.forEach(e -> e.arrival = arrive);
            probeGroupList.add(grp);
        }

        // ---- the assessment's worked examples, verbatim, in their own store (exact expectations are asserted)
        List<SimEvent> exEvents = new ArrayList<>();
        String run = cfg.runId();
        SimEvent e101 = ex(exEvents, SimEvent.sale(eventId(), exStore, exStore + "-T1", Instant.parse("2099-03-09T12:00:00Z"),
                run + "-EX-s101", 1250, SimEvent.Stream.BASE), "2099-03-09T12:01:00Z");             // $12.50, sent 3 times
        ex(exEvents, SimEvent.voidOf(eventId(), exStore, exStore + "-T1", Instant.parse("2099-03-09T12:25:00Z"),
                run + "-EX-s40"), "2099-03-09T12:26:00Z");                                          // v-7 uploaded BEFORE s-40
        ex(exEvents, SimEvent.sale(eventId(), exStore, exStore + "-T2", Instant.parse("2099-03-09T12:20:00Z"),
                run + "-EX-s40", 3000, SimEvent.Stream.BASE), "2099-03-09T14:00:00Z");
        ex(exEvents, SimEvent.returnOf(eventId(), exStore, exStore + "-T1", Instant.parse("2099-03-09T10:00:00Z"),
                run + "-EX-s55", 500), "2099-03-09T10:00:05Z");                                     // r-9 arrives at 10:00 ...
        ex(exEvents, SimEvent.sale(eventId(), exStore, exStore + "-T2", Instant.parse("2099-03-09T09:30:00Z"),
                run + "-EX-s55", 2000, SimEvent.Stream.BASE), "2099-03-09T11:30:00Z");              // ... s-55 at 11:30
        ex(exEvents, SimEvent.sale(eventId(), exStore, exStore + "-T2", Instant.parse("2099-03-09T21:00:00Z"),
                run + "-EX-late", 450, SimEvent.Stream.BASE), "2099-03-10T09:00:00Z");              // Monday 21:00 sale, Tuesday 09:00

        // ---- sales, voids, returns
        int fixedEvents = giftEvents.size() + loyaltyEvents.size() + probeGroups * PROBE_GROUP_EVENTS + exEvents.size();
        int relations = voidN + orphanN + normalReturnN;
        int salesN = uniqueTarget - fixedEvents - relations;
        if (salesN < relations) {
            throw new IllegalArgumentException("--events too small for the scenario mix (need at least ~5000)");
        }
        List<SimEvent> sales = new ArrayList<>(salesN);
        for (int i = 0; i < salesN; i++) {
            String store = stores.get(rng.nextInt(STORES));
            String term = store + "-T" + (1 + rng.nextInt(TERMINALS_PER_STORE));
            sales.add(SimEvent.sale(eventId(), store, term, uniform(WINDOW_START, WINDOW_END),
                    cfg.runId() + "-T" + i, 100 + rng.nextInt(19_900), SimEvent.Stream.BASE));
        }
        List<SimEvent> ordinary = new ArrayList<>(sales);
        ordinary.addAll(loyaltyEvents);

        // default + outage arrival for everything ordinary (relations are layered on top)
        for (SimEvent e : ordinary) {
            e.arrival = baseArrival(e, outages);
        }

        List<SimEvent> shuffledSales = new ArrayList<>(sales);
        Collections.shuffle(shuffledSales, rng);
        int cursor = 0;
        List<SimEvent> relationEvents = new ArrayList<>();
        for (int i = 0; i < orphanN; i++) {            // orphan return: arrives well before its parent sale
            SimEvent s = shuffledSales.get(cursor++);
            SimEvent r = SimEvent.returnOf(eventId(), s.storeId, term(s.storeId), s.occurredAt.plus(minutes(10, 180)),
                    s.ref, 1 + rng.nextInt((int) s.amount));
            r.arrival = baseArrival(r, outages);
            s.arrival = max(s.arrival, r.arrival.plus(minutes(90, 420)));
            relationEvents.add(r);
        }
        for (int i = 0; i < normalReturnN; i++) {      // ordinary return after the sale
            SimEvent s = shuffledSales.get(cursor++);
            SimEvent r = SimEvent.returnOf(eventId(), s.storeId, term(s.storeId), s.occurredAt.plus(minutes(10, 180)),
                    s.ref, 1 + rng.nextInt((int) s.amount));
            r.arrival = max(baseArrival(r, outages), s.arrival.plusSeconds(1));
            relationEvents.add(r);
        }
        for (int i = 0; i < voidN; i++) {
            SimEvent s = shuffledSales.get(cursor++);
            SimEvent v = SimEvent.voidOf(eventId(), s.storeId, term(s.storeId), s.occurredAt.plus(minutes(1, 10)), s.ref);
            v.arrival = baseArrival(v, outages);
            if (i < voidBefore) {                      // void arrives before its sale
                s.arrival = max(s.arrival, v.arrival.plus(minutes(90, 420)));
            } else {
                v.arrival = max(v.arrival, s.arrival.plusSeconds(1));
            }
            relationEvents.add(v);
        }

        // loyalty: random arrival orders across stores (a third are held back for hours)
        for (SimEvent e : loyaltyEvents) {
            if (rng.nextInt(3) == 0) {
                e.arrival = e.arrival.plus(minutes(30, 600));
            }
        }

        // ---- everything goes through a terminal queue
        for (SimEvent e : ordinary) sim.record(e);
        for (SimEvent e : relationEvents) sim.record(e);
        sim.finalizeSequences();

        List<SimEvent> unique = sim.allQueued();
        if (unique.size() != uniqueTarget) {
            throw new IllegalStateException("unique=" + unique.size() + " expected " + uniqueTarget);
        }

        List<Batch> schedule = sim.buildBatches(rng, probeGroupList, List.of(e101), dupTarget, STRESS_TIME, this::batchId);

        Map<String, Long> stats = new LinkedHashMap<>();
        stats.put("uniqueEvents", (long) unique.size());
        stats.put("duplicateEventsSent", (long) dupTarget);
        stats.put("eventsSentThreeTimes", (long) TerminalSimulator.tripleCount(dupTarget) + 1);
        stats.put("totalEventsSent", (long) schedule.stream().mapToInt(b -> b.events().size()).sum());
        stats.put("batches", (long) schedule.size());
        stats.put("stores", (long) STORES + 1);          // 8 + the worked-example store
        stats.put("terminals", (long) (STORES * TERMINALS_PER_STORE));
        stats.put("sales", (long) sales.size());
        stats.put("orphanReturns", (long) orphanN);
        stats.put("normalReturns", (long) normalReturnN);
        stats.put("voidsBeforeSale", (long) voidBefore);
        stats.put("voidsAfterSale", (long) (voidN - voidBefore));
        stats.put("outages", (long) outages.size());
        stats.put("outageDelayedEvents", unique.stream().filter(e -> e.outageDelayed).count());
        stats.put("giftCards", (long) cards);
        stats.put("giftCardEvents", (long) giftEvents.size());
        stats.put("leaseRequests", (long) leasePlans.size());
        stats.put("localLeaseDeclines", sim.localDeclines());
        stats.put("loyaltyCustomers", (long) customers);
        stats.put("loyaltyEvents", (long) loyaltyEvents.size());
        stats.put("probeGroups", (long) probeGroups);
        List<String> allStores = new ArrayList<>(stores);
        allStores.add(exStore);
        Map<String, String> canonical = new LinkedHashMap<>();
        canonical.put("exStore", exStore);
        canonical.put("txnDuplicate", run + "-EX-s101");
        canonical.put("eventDuplicate", e101.eventId.toString());
        canonical.put("txnVoidedBeforeSale", run + "-EX-s40");
        canonical.put("txnOrphanReturn", run + "-EX-s55");
        canonical.put("txnLateSale", run + "-EX-late");
        canonical.put("cardOffline", run + "-GC0");
        canonical.put("cardOnline", run + "-GC1");
        canonical.put("customer", run + "-CUST0");
        return new Workload(unique, schedule, allStores, probeStore, PROBE_GROUP_EVENTS,
                PROBE_GROUP_EVENTS * PROBE_SALE_MINOR, stats, canonical, leasePlans);
    }

    // ------------------------------------------------------------------------------------ helpers

    /**
     * A store asks for {@link TerminalSimulator#LEASE_REQUEST_MINOR} on a card before going offline. The harness
     * computes the expected grant itself ({@code min(request, balance + limit - already leased)}), gives that lease to
     * the store's terminal, and returns the card's running total of leased money.
     */
    private long planLease(List<LeasePlan> plans, String card, String store, String terminal, long loadMinor,
                           long leasedSoFar) {
        long expected = Math.max(0, Math.min(TerminalSimulator.LEASE_REQUEST_MINOR,
                loadMinor + TerminalSimulator.OVERSPEND_LIMIT_MINOR - leasedSoFar));
        UUID requestId = UUID.nameUUIDFromBytes(("lease|" + card + "|" + store).getBytes(StandardCharsets.UTF_8));
        plans.add(new LeasePlan(card, store, TerminalSimulator.LEASE_REQUEST_MINOR, expected, requestId));
        sim.grantLease(terminal, card, expected);
        return leasedSoFar + expected;
    }

    private SimEvent ex(List<SimEvent> into, SimEvent e, String arrivalIso) {
        e.arrival = Instant.parse(arrivalIso);
        sim.record(e);
        into.add(e);
        return e;
    }

    private SimEvent giftLoad(String store, String card, long amt, Instant at) {
        String term = store + "-T" + (1 + rng.nextInt(TERMINALS_PER_STORE));
        SimEvent e = SimEvent.giftLoad(eventId(), store, term, at, card, amt);
        sim.record(e);
        return e;
    }

    private String term(String store) {
        return store + "-T" + (1 + rng.nextInt(TERMINALS_PER_STORE));
    }

    private Duration minutes(int lo, int hi) {
        return Duration.ofMinutes(lo + rng.nextInt(hi - lo + 1));
    }

    private static Instant max(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    /** occurredAt + small flush latency; events that occurred during a store outage arrive only after it ends. */
    private Instant baseArrival(SimEvent e, List<Outage> outages) {
        Instant arrival = e.occurredAt.plusSeconds((long) (-Math.log(1 - rng.nextDouble()) * 180)).plusSeconds(1);
        for (Outage o : outages) {
            if (o.store().equals(e.storeId) && !e.occurredAt.isBefore(o.start()) && e.occurredAt.isBefore(o.end())) {
                Instant late = o.end().plusSeconds(rng.nextInt(600));
                if (late.isAfter(arrival)) {
                    arrival = late;
                    e.outageDelayed = true;
                }
            }
        }
        return arrival;
    }
}
