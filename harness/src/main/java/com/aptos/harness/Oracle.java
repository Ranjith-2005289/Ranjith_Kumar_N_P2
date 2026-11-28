package com.aptos.harness;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Ground truth computed in memory from the DEDUPLICATED generated event set, using only the business rules
 * (never the service's code or database):
 * <ul>
 *   <li>business day = occurredAt − 2h (00:00–01:59 belongs to the previous day);</li>
 *   <li>a voided sale nets to zero on its sale day; a return deducts at the RETURN's business day;</li>
 *   <li>gift cards: loads, offline spend (bounded by terminals x cap), online attempts;</li>
 *   <li>loyalty: PN counters (sum of earns, sum of burns), policy by sign of the net.</li>
 * </ul>
 * Revenue is attributed to the ORIGIN day of each event, which is independent of when a day was closed.
 */
final class Oracle {

    record DayKey(String store, LocalDate day) implements Comparable<DayKey> {
        public int compareTo(DayKey o) {
            int c = store.compareTo(o.store);
            return c != 0 ? c : day.compareTo(o.day);
        }
    }

    static final class GiftExpect {
        long loadTotal;
        long offlineTotal;
        final Set<UUID> offlineEvents = new HashSet<>();
        final Set<String> offlineTerminals = new HashSet<>();
        final Map<String, Long> offlineByStore = new HashMap<>();
        final Set<UUID> onlineEvents = new HashSet<>();
    }

    final Map<DayKey, Long> originNet = new TreeMap<>();
    final Map<String, Long> storeNet = new TreeMap<>();
    final Map<String, GiftExpect> gifts = new TreeMap<>();
    final Map<String, long[]> loyalty = new TreeMap<>();   // {pTotal, nTotal}

    static Oracle compute(List<SimEvent> unique) {
        Oracle o = new Oracle();
        Map<String, SimEvent> saleByTxn = new HashMap<>();
        Set<String> voided = new HashSet<>();
        for (SimEvent e : unique) {
            if (e.kind == SimEvent.Kind.SALE) saleByTxn.put(e.ref, e);
            if (e.kind == SimEvent.Kind.VOID) voided.add(e.ref);
        }
        Set<String> returned = new HashSet<>();
        for (SimEvent e : unique) {
            switch (e.kind) {
                case SALE -> {
                    if (voided.contains(e.ref)) {
                        // sale and void cancel exactly
                        o.add(e.storeId, Days.businessDay(e.occurredAt), 0);
                    } else {
                        o.add(e.storeId, Days.businessDay(e.occurredAt), e.amount);
                    }
                }
                case RETURN -> {
                    if (saleByTxn.containsKey(e.ref) && !voided.contains(e.ref) && returned.add(e.ref)) {
                        o.add(e.storeId, Days.businessDay(e.occurredAt), -e.amount);
                    }
                }
                case GC_LOAD -> o.gifts.computeIfAbsent(e.cardId, k -> new GiftExpect()).loadTotal += e.amount;
                case GC_REDEEM -> {
                    GiftExpect g = o.gifts.computeIfAbsent(e.cardId, k -> new GiftExpect());
                    if (e.isOfflineRedeem()) {
                        g.offlineTotal += e.amount;
                        g.offlineEvents.add(e.eventId);
                        g.offlineTerminals.add(e.terminalId);
                        g.offlineByStore.merge(e.storeId, e.amount, Long::sum);
                    } else {
                        g.onlineEvents.add(e.eventId);
                    }
                }
                case LOY_EARN -> o.loyalty.computeIfAbsent(e.customerId, k -> new long[2])[0] += e.amount;
                case LOY_BURN -> o.loyalty.computeIfAbsent(e.customerId, k -> new long[2])[1] += e.amount;
                default -> { }
            }
        }
        return o;
    }

    private void add(String store, LocalDate day, long delta) {
        originNet.merge(new DayKey(store, day), delta, Long::sum);
        storeNet.merge(store, delta, Long::sum);
    }
}
