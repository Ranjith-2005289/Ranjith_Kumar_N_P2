package com.aptos.harness;

/** Command-line configuration. Every store/card/customer/txn id is prefixed with {@code runId}, so reruns never collide. */
record HarnessConfig(String baseUrl, String runId, long seed, int totalEvents, int workers, int readRps,
                     boolean chaos, String container, double dupRate) {

    static HarnessConfig parse(String[] args) {
        String baseUrl = "http://localhost:8080";
        String runId = "h" + Long.toString(System.currentTimeMillis() / 1000 % 1_000_000_000L, 36);
        long seed = 20260309L;
        int total = 100_000;
        int workers = 8;
        int readRps = 50;
        boolean chaos = false;
        String container = "pos-ledger-app-1-1";
        double dup = 0.12;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--base-url" -> baseUrl = args[++i];
                case "--run-id" -> runId = args[++i];
                case "--seed" -> seed = Long.parseLong(args[++i]);
                case "--events" -> total = Integer.parseInt(args[++i]);
                case "--workers" -> workers = Integer.parseInt(args[++i]);
                case "--read-rps" -> readRps = Integer.parseInt(args[++i]);
                case "--container" -> container = args[++i];
                case "--dup-rate" -> dup = Double.parseDouble(args[++i]);
                case "--chaos" -> chaos = true;
                case "-h", "--help" -> {
                    System.out.println("""
                            Usage: run_harness.sh [--events N] [--seed S] [--workers W] [--read-rps R] [--chaos]
                                                  [--base-url URL] [--container NAME] [--run-id ID] [--dup-rate F]
                              --chaos   kill and restart one app replica (docker kill/start NAME) mid-run""");
                    System.exit(0);
                }
                default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
            }
        }
        return new HarnessConfig(baseUrl, runId, seed, total, workers, readRps, chaos, container, dup);
    }
}
