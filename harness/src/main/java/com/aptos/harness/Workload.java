package com.aptos.harness;

import java.util.List;
import java.util.Map;

/** Everything the generator produced: the unique event set (for the oracle) and the arrival schedule. */
record Workload(List<SimEvent> uniqueEvents, List<Batch> schedule, List<String> stores, String probeStore,
                int probeGroupEvents, int probeGroupAmountMinor, Map<String, Long> stats,
                Map<String, String> canonical, List<LeasePlan> leasePlans) {

    int sentEvents() {
        return schedule.stream().mapToInt(b -> b.events().size()).sum();
    }
}
