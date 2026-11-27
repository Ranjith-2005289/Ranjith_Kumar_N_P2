# Ledger harness

Standalone, black-box verification of the POS ledger over HTTP (Java 21 + Jackson only; shares no code with `src/`).

```
docker compose up --build -d
./harness/run_harness.sh              # 100,000 events, 8 writers, 50 RPS reads; exit 0 only if every invariant passes
./harness/run_harness.sh --chaos      # also `docker kill`/`start` pos-ledger-app-1-1 mid-run
./harness/run_harness.sh --events 10000 --seed 7 --workers 4
```

| Class | Role |
|---|---|
| `DataGenerator` | Builds the dataset (duplicates, orphans, outages, gift-card race, loyalty, atomic probe batches) |
| `TerminalSimulator` | Terminals with local queues and the per-card offline cap; builds the batch schedule |
| `ChaosLoadRunner` | Concurrent writers, 50 RPS readers, mid-run closes/snapshot, optional replica kill |
| `Oracle` + `InvariantChecker` | Independent ground truth; asserts the invariants against the live REST API |

Every store/card/customer/txn id is prefixed with a per-run id, so reruns against a non-empty database stay independent.
