package com.aptos.harness;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.LongAdder;

/** Entry point: generate -> simulate terminals -> load/chaos run -> oracle + invariants -> report -> exit code. */
public final class HarnessMain {

    public static void main(String[] args) throws Exception {
        HarnessConfig cfg = HarnessConfig.parse(args);
        HttpApi api = new HttpApi(cfg.baseUrl());
        long t0 = System.nanoTime();

        banner("Aptos POS Ledger harness  run=" + cfg.runId() + "  seed=" + cfg.seed() + "  target=" + cfg.baseUrl());
        waitForHealth(api);

        Workload w = new DataGenerator(cfg).generate();
        System.out.println("Workload generated:");
        w.stats().forEach((k, v) -> System.out.printf("  %-24s %,d%n", k, v));

        ChaosLoadRunner.RunResult run = new ChaosLoadRunner(api, cfg, w).run();
        System.out.printf("%nIngestion finished in %.1fs (%,.0f events/s sent); chaos=%s%n", run.seconds,
                w.sentEvents() / Math.max(0.001, run.seconds), run.chaosNote);

        System.out.println("\nVerifying invariants against the live API (this includes snapshot + 2 full rebuilds)...");
        List<InvariantChecker.Check> checks = new InvariantChecker(api, cfg, w, run).runAll();

        report(cfg, w, run, api, checks, (System.nanoTime() - t0) / 1e9);
        boolean allPass = checks.stream().allMatch(InvariantChecker.Check::pass);
        System.exit(allPass ? 0 : 1);
    }

    private static void waitForHealth(HttpApi api) throws InterruptedException {
        for (int i = 0; i < 60; i++) {
            HttpApi.Resp r = api.get("/actuator/health", Duration.ofSeconds(3));
            if (r.ok()) {
                System.out.println("Stack healthy (served by " + r.servedBy() + ")");
                return;
            }
            Thread.sleep(2000);
        }
        System.err.println("Ledger not reachable / healthy at the base URL after 120s");
        System.exit(2);
    }

    private static void report(HarnessConfig cfg, Workload w, ChaosLoadRunner.RunResult run, HttpApi api,
                               List<InvariantChecker.Check> checks, double totalSeconds) {
        Map<String, Long> served = new TreeMap<>();
        api.servedBy.forEach((k, v) -> served.put(k, v.sum()));
        Map<String, Long> status = new TreeMap<>();
        api.statusCounts.forEach((k, v) -> status.put(k, v.sum()));

        banner("AUDIT REPORT");
        System.out.printf("%-4s %-58s %-6s%n", "#", "Invariant", "Result");
        System.out.println("-".repeat(72));
        for (InvariantChecker.Check c : checks) {
            System.out.printf("%-4s %-58s %-6s%n", c.id(), c.name(), c.pass() ? "PASS" : "FAIL");
            wrap("     ", c.evidence(), 108).forEach(System.out::println);
        }
        System.out.println("-".repeat(72));
        System.out.println("Traffic served by replica (X-Served-By): " + served);
        System.out.println("HTTP status histogram (all requests):    " + status);
        System.out.printf("Run: %,d events sent (%,d unique + %,d exact duplicates), %,d batches, %d writer threads, "
                        + "%d RPS read loop, %.1fs total%n", w.sentEvents(), w.uniqueEvents().size(),
                w.stats().get("duplicateEventsSent"), w.schedule().size(), cfg.workers(), cfg.readRps(), totalSeconds);
        boolean ok = checks.stream().allMatch(InvariantChecker.Check::pass);
        long passed = checks.stream().filter(InvariantChecker.Check::pass).count();
        banner((ok ? "RESULT: PASS" : "RESULT: FAIL") + "  (" + passed + "/" + checks.size() + " checks)  exit code " + (ok ? 0 : 1));
    }

    private static List<String> wrap(String indent, String text, int width) {
        java.util.ArrayList<String> lines = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder(indent);
        for (String word : text.split(" ")) {
            if (cur.length() + word.length() + 1 > width && cur.length() > indent.length()) {
                lines.add(cur.toString());
                cur = new StringBuilder(indent);
            }
            cur.append(word).append(' ');
        }
        lines.add(cur.toString().stripTrailing());
        return lines;
    }

    private static void banner(String s) {
        System.out.println("\n" + "=".repeat(72));
        System.out.println(s);
        System.out.println("=".repeat(72));
    }
}
