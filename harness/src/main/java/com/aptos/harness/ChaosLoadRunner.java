package com.aptos.harness;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Replays the arrival schedule against the live stack with concurrent writers, a 50 RPS reader loop, mid-run day
 * closes (while late events are still in flight), a mid-run snapshot, and optional replica kill/restart.
 */
final class ChaosLoadRunner {

    record CloseRecord(String store, LocalDate day, long totalMinor, String closeHash, String status) {}

    /** Everything the invariant checker needs from the run. */
    static final class RunResult {
        final LongAdder acceptedSum = new LongAdder();
        final LongAdder duplicateSum = new LongAdder();
        final LongAdder parkedSum = new LongAdder();
        final LongAdder batchesOk = new LongAdder();
        final LongAdder batchesLost = new LongAdder();
        final ConcurrentLinkedQueue<String> lostBatchErrors = new ConcurrentLinkedQueue<>();
        final Map<String, CloseRecord> closes = new ConcurrentHashMap<>();
        final LongAdder closeFailures = new LongAdder();
        final LongAdder leasesRequested = new LongAdder();
        final ConcurrentLinkedQueue<String> leaseMismatches = new ConcurrentLinkedQueue<>();
        final LongAdder readsIssued = new LongAdder();
        final LongAdder readsCompleted = new LongAdder();
        final LongAdder readsOk = new LongAdder();
        final LongAdder reads404 = new LongAdder();
        final LongAdder reads5xx = new LongAdder();
        final LongAdder readsIoError = new LongAdder();
        final LongAdder readsRetriedAfterKill = new LongAdder();
        final LongAdder readsOtherStatus = new LongAdder();
        final LongAdder probeReads = new LongAdder();
        final LongAdder partialBatchObservations = new LongAdder();
        final LongAdder nonMonotonicObservations = new LongAdder();
        final LongAdder closedDayMutationsObserved = new LongAdder();
        final ConcurrentLinkedQueue<String> readViolations = new ConcurrentLinkedQueue<>();
        volatile String midRunSnapshotHash;
        volatile String chaosNote = "off";
        volatile double seconds;
        volatile double readSeconds;
    }

    private final HttpApi api;
    private final HarnessConfig cfg;
    private final Workload workload;
    private final RunResult res = new RunResult();

    private final ConcurrentHashMap<String, ExecutorService> lanes = new ConcurrentHashMap<>();
    private ExecutorService freePool;
    private final AtomicInteger inFlight = new AtomicInteger();
    private Semaphore permits;

    // read-loop state
    private final ConcurrentHashMap<String, long[]> closedSeen = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> closedHashSeen = new ConcurrentHashMap<>();
    private volatile long probeMaxTotal = Long.MIN_VALUE;
    private final Object probeLock = new Object();

    ChaosLoadRunner(HttpApi api, HarnessConfig cfg, Workload workload) {
        this.api = api;
        this.cfg = cfg;
        this.workload = workload;
    }

    RunResult run() throws Exception {
        freePool = Executors.newFixedThreadPool(cfg.workers());
        permits = new Semaphore(cfg.workers() * 2);

        // business days whose 02:00 close happens mid-run (store days Mar 9 and Mar 10; Mar 11 stays open)
        List<LocalDate> closeDays = List.of(LocalDate.of(2099, 3, 9), LocalDate.of(2099, 3, 10));
        boolean[] closed = new boolean[closeDays.size()];

        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();
        ExecutorService readerPool = Executors.newFixedThreadPool(32);
        long readStart = System.nanoTime();
        long periodNanos = 1_000_000_000L / Math.max(1, cfg.readRps());
        Random readRng = new Random(cfg.seed() ^ 0x5eadL);
        ticker.scheduleAtFixedRate(() -> {
            res.readsIssued.increment();
            long pick = readRng.nextLong();
            readerPool.execute(() -> oneRead(pick));
        }, 0, periodNanos, TimeUnit.NANOSECONDS);

        List<Batch> schedule = workload.schedule();
        long start = System.nanoTime();
        int n = schedule.size();
        int nextProgress = 10;
        boolean killed = false;
        boolean snapshotTaken = false;
        boolean leasesGranted = false;
        for (int i = 0; i < n; i++) {
            Batch b = schedule.get(i);

            // Stores lease card balance from the ledger while still online, i.e. after the cards were loaded and
            // before any offline redemption or online race reaches the server.
            if (!leasesGranted && ("GC-RACE".equals(b.label()) || "GC-DUP".equals(b.label()))) {
                leasesGranted = true;
                awaitIdle();
                requestLeases();
            }

            // 02:00 close of a business day, while earlier/late batches are still in flight on other threads
            for (int d = 0; d < closeDays.size(); d++) {
                if (!closed[d] && !b.virtualTime().isBefore(Days.closeInstant(closeDays.get(d)))) {
                    closed[d] = true;
                    closeDay(closeDays.get(d));
                }
            }
            int pct = (int) ((long) i * 100 / n);
            if (cfg.chaos() && !killed && pct >= 40) {
                killed = true;
                triggerChaos();
            }
            if (!snapshotTaken && pct >= 60) {
                snapshotTaken = true;
                HttpApi.Resp r = api.postWithRetry("/api/v1/admin/snapshots", null, Duration.ofMinutes(20), 5);
                res.midRunSnapshotHash = r.ok() ? r.body().path("stateHash").asText() : "FAILED(" + r.status() + ")";
                log("mid-run snapshot taken (ingestion paused briefly): " + res.midRunSnapshotHash.substring(0, 12) + "…");
            }
            if (pct >= nextProgress) {
                log(String.format("progress %3d%%  batches=%d/%d  inFlight=%d  retries=%d", pct, i, n, inFlight.get(),
                        api.retries.sum()));
                nextProgress += 10;
            }

            if (b.barrierBefore()) {
                awaitIdle();
            }
            permits.acquire();
            inFlight.incrementAndGet();
            ExecutorService target = b.lane() == null ? freePool
                    : lanes.computeIfAbsent(b.lane(), l -> Executors.newSingleThreadExecutor());
            target.execute(() -> {
                try {
                    sendBatch(b);
                } finally {
                    inFlight.decrementAndGet();
                    permits.release();
                }
            });
        }
        awaitIdle();
        res.seconds = (System.nanoTime() - start) / 1e9;

        // keep reading for a moment after the last write, then stop
        Thread.sleep(1500);
        ticker.shutdownNow();
        readerPool.shutdown();
        readerPool.awaitTermination(30, TimeUnit.SECONDS);
        res.readSeconds = (System.nanoTime() - readStart) / 1e9;
        lanes.values().forEach(ExecutorService::shutdown);
        freePool.shutdown();
        return res;
    }

    // ------------------------------------------------------------------------------- writers

    private void sendBatch(Batch b) {
        HttpApi.Resp r = api.postWithRetry("/api/v1/events/batch", b.toJson(api.mapper), Duration.ofSeconds(120), 60);
        if (r.ok()) {
            res.batchesOk.increment();
            res.acceptedSum.add(r.body().path("acceptedCount").asLong());
            res.duplicateSum.add(r.body().path("duplicateCount").asLong());
            res.parkedSum.add(r.body().path("parkedCount").asLong());
        } else {
            res.batchesLost.increment();
            res.lostBatchErrors.add(b.label() + " " + b.batchId() + " -> HTTP " + r.status() + " " + abbreviate(r.raw()));
        }
    }

    /** Sequential, in the plan's order, so the ledger's answers are comparable to the harness' own arithmetic. */
    private void requestLeases() {
        log("stores request " + workload.leasePlans().size() + " gift-card balance leases before going offline");
        for (LeasePlan p : workload.leasePlans()) {
            String body = api.mapper.createObjectNode().put("storeId", p.storeId())
                    .put("requestedMinor", p.requestedMinor()).put("requestId", p.requestId().toString()).toString();
            HttpApi.Resp r = api.postWithRetry("/api/v1/gift-cards/" + p.cardId() + "/leases", body,
                    Duration.ofSeconds(60), 30);
            res.leasesRequested.increment();
            long granted = r.ok() ? r.body().path("leaseGrantedMinor").asLong(-1) : -1;
            if (granted != p.expectedGrantedMinor()) {
                res.leaseMismatches.add(p.cardId() + "/" + p.storeId() + " granted " + granted + " expected "
                        + p.expectedGrantedMinor() + (r.ok() ? "" : " (HTTP " + r.status() + ")"));
            }
        }
    }

    private void closeDay(LocalDate day) {
        log("closing business day " + day + " for " + workload.stores().size() + " stores (late events still in flight)");
        for (String store : workload.stores()) {
            HttpApi.Resp r = api.postWithRetry("/api/v1/stores/" + store + "/days/" + day + "/close", null,
                    Duration.ofSeconds(120), 60);
            if (r.ok() && "CLOSED".equals(r.body().path("status").asText())) {
                res.closes.put(store + "|" + day, new CloseRecord(store, day, r.body().path("totalMinor").asLong(),
                        r.body().path("closeHash").asText(), "CLOSED"));
            } else {
                res.closeFailures.increment();
                res.lostBatchErrors.add("CLOSE " + store + " " + day + " -> HTTP " + r.status() + " " + abbreviate(r.raw()));
            }
        }
    }

    private void awaitIdle() throws InterruptedException {
        while (inFlight.get() > 0) {
            Thread.sleep(5);
        }
    }

    private void triggerChaos() {
        Thread t = new Thread(() -> {
            try {
                log("CHAOS: docker kill " + cfg.container());
                int k = new ProcessBuilder("docker", "kill", cfg.container()).redirectErrorStream(true).start().waitFor();
                Thread.sleep(8000);
                log("CHAOS: docker start " + cfg.container());
                int s = new ProcessBuilder("docker", "start", cfg.container()).redirectErrorStream(true).start().waitFor();
                res.chaosNote = "killed " + cfg.container() + " (exit " + k + "), restarted after 8s (exit " + s + ")";
            } catch (Exception e) {
                res.chaosNote = "chaos failed: " + e;
            }
        }, "chaos");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------------------------- readers

    /** One of the 50 RPS reads: probe totals (batch atomicity), store totals, store-day views. */
    private void oneRead(long pick) {
        Random r = new Random(pick);
        List<String> stores = workload.stores();
        int kind = r.nextInt(10);
        String path;
        boolean probeTotals = false;
        String dayKey = null;
        if (kind < 4) {
            path = "/api/v1/stores/" + workload.probeStore() + "/totals";
            probeTotals = true;
        } else if (kind < 6) {
            LocalDate d = LocalDate.of(2099, 3, 9 + r.nextInt(3));
            path = "/api/v1/stores/" + workload.probeStore() + "/days/" + d;
            dayKey = workload.probeStore() + "|" + d;
        } else if (kind < 8) {
            path = "/api/v1/stores/" + stores.get(r.nextInt(stores.size())) + "/totals";
        } else {
            String s = stores.get(r.nextInt(stores.size()));
            LocalDate d = LocalDate.of(2099, 3, 9 + r.nextInt(3));
            path = "/api/v1/stores/" + s + "/days/" + d;
            dayKey = s + "|" + d;
        }
        HttpApi.Resp resp = api.get(path, Duration.ofSeconds(20));
        if (resp.status() == -1 && cfg.chaos()) {
            // A replica was killed while this response was being streamed: Nginx cannot fail over once headers are
            // sent. Like any client, retry the idempotent GET once. HTTP 5xx are never retried, and without --chaos
            // a transport error is a failure.
            res.readsRetriedAfterKill.increment();
            resp = api.get(path, Duration.ofSeconds(20));
        }
        res.readsCompleted.increment();
        if (resp.status() == -1) {
            res.readsIoError.increment();
            violation("read I/O error on " + path + ": " + abbreviate(resp.raw()));
            return;
        }
        if (resp.status() >= 500) {
            res.reads5xx.increment();
            violation("HTTP " + resp.status() + " on " + path);
            return;
        }
        if (resp.status() == 404) {
            res.reads404.increment();      // day/store has no rows yet: legitimate early in the run
            return;
        }
        if (resp.status() != 200 || resp.body() == null) {
            res.readsOtherStatus.increment();
            violation("unexpected HTTP " + resp.status() + " on " + path);
            return;
        }
        res.readsOk.increment();
        JsonNode body = resp.body();
        if (probeTotals) {
            res.probeReads.increment();
            long net = body.path("netTotalMinor").asLong();
            if (net % workload.probeGroupAmountMinor() != 0) {
                res.partialBatchObservations.increment();
                violation("PARTIAL BATCH visible: probe store total " + net + " is not a multiple of "
                        + workload.probeGroupAmountMinor());
            }
            synchronized (probeLock) {
                if (net < probeMaxTotal) {
                    res.nonMonotonicObservations.increment();
                    violation("probe total went backwards: " + net + " < " + probeMaxTotal);
                } else {
                    probeMaxTotal = net;
                }
            }
        } else if (dayKey != null) {
            String status = body.path("status").asText();
            long total = body.path("totalMinor").asLong();
            if (dayKey.startsWith(workload.probeStore()) && total % workload.probeGroupAmountMinor() != 0) {
                res.partialBatchObservations.increment();
                violation("PARTIAL BATCH visible: probe day total " + total + " on " + dayKey);
            }
            if ("CLOSED".equals(status)) {
                String hash = body.path("closeHash").asText("");
                long[] first = closedSeen.putIfAbsent(dayKey, new long[] {total});
                String firstHash = closedHashSeen.putIfAbsent(dayKey, hash);
                if ((first != null && first[0] != total) || (firstHash != null && !firstHash.equals(hash))
                        || hash.length() != 64) {
                    res.closedDayMutationsObserved.increment();
                    violation("closed day " + dayKey + " changed or lacks hash: total=" + total + " hash=" + hash);
                }
            }
        }
    }

    private void violation(String msg) {
        if (res.readViolations.size() < 20) {
            res.readViolations.add(msg);
        }
    }

    static String abbreviate(String s) {
        if (s == null) return "";
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    private static void log(String msg) {
        System.out.println("[harness " + Instant.now().toString().substring(11, 19) + "] " + msg);
    }
}
