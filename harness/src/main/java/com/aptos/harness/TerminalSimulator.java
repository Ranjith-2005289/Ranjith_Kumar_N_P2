package com.aptos.harness;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Simulated POS terminals. Each terminal buffers events in a local queue (it may be offline for hours), enforces the
 * balance lease its store obtained from the ledger BEFORE queuing an offline gift-card redemption, and later flushes
 * its queue as batches. A terminal can therefore never approve more than its lease for one card, and the ledger never
 * leases more than {@code balance + limit} in total, so the card's overspend can never pass the hard limit.
 */
final class TerminalSimulator {

    /** The server-side per-terminal cap (gift_cards.offline_cap_minor): one redemption above it is flagged. */
    static final long OFFLINE_CAP_MINOR = 2500;
    /** The per-card HARD overspend limit (gift_cards.overspend_limit_minor) that leases enforce. */
    static final long OVERSPEND_LIMIT_MINOR = 2500;
    /** What every store asks for when it requests a lease before going offline. */
    static final long LEASE_REQUEST_MINOR = 2500;

    static final class Terminal {
        final String id;
        final String storeId;
        final Map<String, Long> offlineSpentByCard = new HashMap<>();
        final Map<String, Long> leaseByCard = new HashMap<>();
        final List<SimEvent> queue = new ArrayList<>();
        long localDeclines;

        Terminal(String id, String storeId) {
            this.id = id;
            this.storeId = storeId;
        }

        /** @return false if the lease refused the redemption (the customer is told no at the till). */
        boolean record(SimEvent e) {
            if (e.isOfflineRedeem()) {
                long spent = offlineSpentByCard.getOrDefault(e.cardId, 0L);
                if (spent + e.amount > leaseByCard.getOrDefault(e.cardId, 0L)) {
                    localDeclines++;
                    return false;
                }
                offlineSpentByCard.put(e.cardId, spent + e.amount);
            }
            queue.add(e);
            return true;
        }
    }

    private final Map<String, Terminal> terminals = new LinkedHashMap<>();

    Terminal addTerminal(String terminalId, String storeId) {
        return terminals.computeIfAbsent(terminalId, id -> new Terminal(id, storeId));
    }

    boolean record(SimEvent e) {
        return terminals.get(e.terminalId).record(e);
    }

    /** The lease this terminal's store was granted for {@code cardId} (known before it goes offline). */
    void grantLease(String terminalId, String cardId, long grantedMinor) {
        terminals.get(terminalId).leaseByCard.put(cardId, grantedMinor);
    }

    long localDeclines() {
        return terminals.values().stream().mapToLong(t -> t.localDeclines).sum();
    }

    List<SimEvent> allQueued() {
        List<SimEvent> all = new ArrayList<>();
        terminals.values().forEach(t -> all.addAll(t.queue));
        return all;
    }

    /** Per-terminal monotonically increasing sequence numbers in occurrence order. */
    void finalizeSequences() {
        for (Terminal t : terminals.values()) {
            t.queue.sort(Comparator.comparing((SimEvent e) -> e.occurredAt).thenComparing(e -> e.eventId));
            long seq = 1;
            for (SimEvent e : t.queue) {
                e.seq = seq++;
            }
        }
    }

    // --------------------------------------------------------------------------------- batching

    /**
     * Turns terminal queues into the arrival schedule (sorted by virtual time): ordinary flushes (large when a store
     * outage ended), probe groups, the gift-card seed + race batches, and re-sent duplicates.
     */
    List<Batch> buildBatches(Random rng, List<List<SimEvent>> probeGroups, List<SimEvent> forcedTriples, int dupTarget,
                             Instant stressTime, Supplier<UUID> batchIds) {
        List<Batch> out = new ArrayList<>();

        // 1. ordinary terminal flushes
        for (Terminal t : terminals.values()) {
            List<SimEvent> base = t.queue.stream().filter(e -> e.stream == SimEvent.Stream.BASE)
                    .sorted(Comparator.comparing((SimEvent e) -> e.arrival).thenComparing(e -> e.eventId)).toList();
            List<SimEvent> group = new ArrayList<>();
            for (SimEvent e : base) {
                if (!group.isEmpty() && !sameFlush(group, e)) {
                    out.add(flush(t.storeId, group, batchIds, "FLUSH"));
                    group = new ArrayList<>();
                }
                group.add(e);
            }
            if (!group.isEmpty()) {
                out.add(flush(t.storeId, group, batchIds, "FLUSH"));
            }
        }

        // 2. atomic probe groups (each is exactly one batch)
        for (List<SimEvent> g : probeGroups) {
            out.add(flush(g.get(0).storeId, g, batchIds, "PROBE"));
        }

        // 3. gift cards: seed (loads) then race
        List<SimEvent> loads = allQueued().stream().filter(e -> e.stream == SimEvent.Stream.SEED).toList();
        for (int i = 0; i < loads.size(); i += 20) {
            List<SimEvent> chunk = loads.subList(i, Math.min(loads.size(), i + 20));
            out.add(new Batch(batchIds.get(), null, new ArrayList<>(chunk),
                    stressTime.minusSeconds(60).plusMillis(i), false, "GC-SEED"));
        }
        Map<String, List<Batch>> raceByCard = new LinkedHashMap<>();
        List<SimEvent> stress = allQueued().stream().filter(e -> e.stream == SimEvent.Stream.STRESS)
                .sorted(Comparator.comparing((SimEvent e) -> e.cardId).thenComparing(e -> e.occurredAt)).toList();
        Map<String, List<SimEvent>> byCardTerminal = new LinkedHashMap<>();
        for (SimEvent e : stress) {
            String key = e.isOfflineRedeem() ? e.cardId + "|" + e.terminalId : e.cardId + "|" + e.eventId;
            byCardTerminal.computeIfAbsent(key, k -> new ArrayList<>()).add(e);
        }
        int cardIdx = -1;
        String lastCard = null;
        boolean first = true;
        for (var entry : byCardTerminal.entrySet()) {
            List<SimEvent> evs = entry.getValue();
            String card = evs.get(0).cardId;
            if (!card.equals(lastCard)) {
                cardIdx++;
                lastCard = card;
            }
            Batch b = new Batch(batchIds.get(), null, evs, stressTime.plusMillis(cardIdx).plusNanos(rng.nextInt(900_000)),
                    first, "GC-RACE");
            first = false;
            raceByCard.computeIfAbsent(card, c -> new ArrayList<>()).add(b);
            out.add(b);
        }

        // 4. exact duplicates: the same event_id re-sent later in other batches (lost acks, replays, two replicas).
        //    Most are sent twice in total; some (incl. the PDF's e-101) arrive THREE times.
        record Copy(SimEvent event, Instant arrival) {}
        List<SimEvent> pool = new ArrayList<>(allQueued());
        pool.removeAll(forcedTriples);
        Collections.shuffle(pool, rng);
        int triples = tripleCount(dupTarget);
        int singles = dupTarget - 2 * forcedTriples.size() - 2 * triples;
        if (singles < 0 || triples + singles > pool.size()) {
            throw new IllegalStateException("cannot place " + dupTarget + " duplicate sends");
        }
        List<Copy> copies = new ArrayList<>();
        for (SimEvent e : forcedTriples) {
            copies.add(new Copy(e, e.arrival.plus(Duration.ofMinutes(3))));
            copies.add(new Copy(e, e.arrival.plus(Duration.ofMinutes(45))));     // outside the 30-min dup-batch window
        }
        for (int i = 0; i < triples + singles; i++) {
            SimEvent e = pool.get(i);
            copies.add(new Copy(e, e.arrival.plus(Duration.ofMinutes(20 + rng.nextInt(460)))));
            if (i < triples) {
                copies.add(new Copy(e, e.arrival.plus(Duration.ofMinutes(500 + rng.nextInt(400)))));
            }
        }
        Map<String, List<Copy>> dupByStore = new LinkedHashMap<>();
        for (Copy c : copies) {
            SimEvent e = c.event();
            if (e.stream == SimEvent.Stream.SEED || e.stream == SimEvent.Stream.STRESS) {
                out.add(new Batch(batchIds.get(), null, List.of(e),
                        stressTime.plusMillis(20).plusNanos(rng.nextInt(900_000)), false, "GC-DUP"));
            } else {
                dupByStore.computeIfAbsent(e.storeId, st -> new ArrayList<>()).add(c);
            }
        }
        for (var entry : dupByStore.entrySet()) {
            List<Copy> list = new ArrayList<>(entry.getValue());
            list.sort(Comparator.comparing(Copy::arrival).thenComparing(c -> c.event().eventId));
            List<SimEvent> group = new ArrayList<>();
            Instant start = null;
            Instant last = null;
            for (Copy c : list) {
                if (!group.isEmpty() && (group.size() >= 300 || Duration.between(start, c.arrival()).toMinutes() > 30)) {
                    out.add(new Batch(batchIds.get(), entry.getKey(), group, last, false, "DUP"));
                    group = new ArrayList<>();
                }
                if (group.isEmpty()) {
                    start = c.arrival();
                }
                group.add(c.event());
                last = c.arrival();
            }
            if (!group.isEmpty()) {
                out.add(new Batch(batchIds.get(), entry.getKey(), group, last, false, "DUP"));
            }
        }

        out.sort(Comparator.comparing(Batch::virtualTime));
        return out;
    }

    /** Number of randomly chosen events that are sent three times (the rest of the duplicates are sent twice). */
    static int tripleCount(int dupTarget) {
        return Math.max(1, dupTarget / 40);
    }

    private static boolean sameFlush(List<SimEvent> group, SimEvent next) {
        SimEvent first = group.get(0);
        boolean outage = first.outageDelayed;
        if (outage != next.outageDelayed) {
            return false;
        }
        int limit = outage ? 1000 : 500;
        long windowMin = outage ? 15 : 60;
        return group.size() < limit && Duration.between(first.arrival, next.arrival).toMinutes() <= windowMin;
    }

    private static Batch flush(String lane, List<SimEvent> events, Supplier<UUID> batchIds, String label) {
        Instant t = events.stream().map(e -> e.arrival).max(Comparator.naturalOrder()).orElseThrow();
        return new Batch(batchIds.get(), lane, new ArrayList<>(events), t, false, label);
    }
}
