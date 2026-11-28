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
| `TerminalSimulator` | Terminals with local queues that spend only inside the balance lease their store obtained; builds the batch schedule |
| `ChaosLoadRunner` | Concurrent writers, 50 RPS readers, mid-run closes/snapshot, optional replica kill |
| `Oracle` + `InvariantChecker` | Independent ground truth; asserts the invariants against the live REST API |

Every store/card/customer/txn id is prefixed with a per-run id, so reruns against a non-empty database stay independent.

The simulated calendar is in year 2099 so the application's automatic 02:00 close job (which closes days older than "now") never touches simulated days; the harness closes its own days at their virtual 02:00. Before going offline every store requests a gift-card balance lease (`POST /api/v1/gift-cards/{id}/leases`); invariant 4 asserts each grant equals the harness's own arithmetic and that every card's overspend stays at or below the hard limit (2500).
