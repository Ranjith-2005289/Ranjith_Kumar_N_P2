#!/usr/bin/env bash
# Compiles the standalone harness (Java 21 + Jackson, no other runtime) and runs it against the running stack.
#   ./harness/run_harness.sh                  full 100,000-event workload, 50 RPS reads
#   ./harness/run_harness.sh --chaos          also kill/restart pos-ledger-app-1-1 mid-run
#   ./harness/run_harness.sh --events 10000   smaller workload (minimum ~5000)
#   ./harness/run_harness.sh --help
# Exit code 0 only if every invariant passes.
set -euo pipefail
cd "$(dirname "$0")"

command -v java >/dev/null || { echo "java (21+) is required" >&2; exit 127; }
command -v mvn  >/dev/null || { echo "mvn is required to build the harness" >&2; exit 127; }

mvn -q -B -DskipTests package
exec java -Xmx2g -jar target/ledger-harness.jar "$@"
