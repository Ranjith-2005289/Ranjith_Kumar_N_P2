# Offline-First POS Ledger with Gift Card Protection

A grocery-chain POS ledger that ingests **at-least-once, out-of-order, offline-buffered event batches** and still produces exact, auditable, reproducible books: duplicate events never double-count, voids and returns may arrive before their sales, a business day closes at **02:00** and then never changes (late events become forward adjustments), gift cards are bounded-safe offline and linearizable online, and loyalty balances converge regardless of arrival order. Every read model can be rebuilt from the append-only event log and proven identical by a SHA-256 digest.

Java 21 · Spring Boot 3.4 · PostgreSQL 16 · Flyway · Nginx · Docker Compose.
Design rationale, data model, consistency model and failure modes: **[DESIGN.md](DESIGN.md)**.

## Architecture at a glance

```
terminals ──► Nginx :8080 ──► app-1 ─┐
 (offline      (round-robin,   app-2 ─┴──► PostgreSQL 16: event_log (append-only) + projections + snapshots
  queues)       idempotent failover)
```

Layers (dependencies point inward): `api` → `application` (handlers, services, **ports**) → `domain` (pure Java 21, no framework imports apart from Jackson annotations on the event types); `infrastructure.persistence` implements the ports with JDBC.

### OOP, SOLID and patterns used

| Concept | Where |
|---|---|
| **Encapsulation** | `GiftCard` (balance, cap and status change only through `load` / `redeemOnline` / `recordOfflineRedemption`), `LoyaltyPNCounter`, `RedemptionOutcome`. `Money` is an overflow-safe value object covered by unit tests; the ledger itself passes `long` minor units. |
| **Abstraction** | Repository **ports** in `application.port` (`EventStoreRepository`, `GiftCardRepository`, …); services depend on interfaces, JDBC lives behind them. |
| **Polymorphism** | Sealed `PosEvent` hierarchy of records (JSON-typed via `@JsonTypeInfo`) with exhaustive `switch`; one `EventHandler<T>` per event type. |
| **Inheritance / composition** | Small sealed/record hierarchies and exception types; behaviour is composed (handlers + services + ports) rather than inherited. |
| **S**ingle responsibility | One handler per event type; `DayClosePostingService` owns "post to open day or book an adjustment"; `BatchIngestionService` only retries, `BatchTransactionalProcessor` only applies. |
| **O**pen/closed | `EventHandlerRegistry` discovers all `EventHandler` beans by constructor injection: a new event type is a new class, no edits elsewhere. |
| **L**iskov | Every handler is substitutable behind `EventHandler<T>`; `PosEvent` subtypes are interchangeable in the pipeline. |
| **I**nterface segregation | 11 narrow ports (`TransactionRepository`, `ParkedReturnRepository`, `LedgerLockRepository`, …); separate write / read / admin controllers. |
| **D**ependency inversion | Application layer owns the ports; infrastructure implements them. |
| **Strategy + Factory** | `EventHandler<T>` strategies selected by `EventHandlerRegistry` (a dispatcher/factory keyed by event class). |
| **State** | `TransactionStatus` (COMPLETED → VOIDED/RETURNED), `StoreDayStatus` (OPEN → CLOSED), `GiftCardStatus`, `LoyaltyPolicyStatus`, each with explicit transition rules. |
| **Event sourcing + Memento** | Append-only `event_log` is the source of truth; `ledger_snapshots` are point-in-time mementos of the projections, enabling snapshot + tail rebuilds. |
| **Unit of Work** | One `SERIALIZABLE` transaction per batch (`BatchTransactionalProcessor`) applies event insert + all projection effects atomically. |

## Quick start

Prerequisites: Docker (running), JDK 21+, Maven 3.9+.

### 1. Start the stack (4 containers)

```bash
docker compose up --build -d      # postgres, app-1, app-2, nginx
docker compose ps                 # all four should be "healthy" (~40s)
curl -s http://localhost:8080/actuator/health          # {"status":"UP",...}
```

Everything is reached through Nginx at **http://localhost:8080**; each response carries `X-Served-By: app-1|app-2`. Try a batch:

```bash
curl -si -X POST http://localhost:8080/api/v1/events/batch -H 'Content-Type: application/json' -d '{
  "batchId":"11111111-1111-1111-1111-111111111111",
  "events":[{"eventId":"aaaaaaaa-0000-0000-0000-000000000001","storeId":"store-1","terminalId":"t1","seq":1,
             "occurredAt":"2026-03-10T10:00:00Z","payload":{"type":"SALE","txnId":"T-1","amountMinor":4200}}]}'
curl -s http://localhost:8080/api/v1/stores/store-1/days/2026-03-10
```

Keep the stack running for steps 2-3; the tear-down command is at the end of step 3.

### 2. Run the tests (68)

```bash
mvn clean test        # needs Docker running: integration tests start PostgreSQL 16 via Testcontainers (~1-2 min)
```

| Suite | Tests |
|---|---|
| Domain unit tests (`Money`, `BusinessDayResolver`, `GiftCard`, `LoyaltyPNCounter`, state/events) | 29 |
| Assessment page-6 worked examples, verbatim (`e-101` ×3, `v-7`/`s-40`, `r-9`/`s-55`, Monday close + `+450`, $30 card offline and online, `500-300-300`, totals-table SHA-256) | 8 |
| Worked examples against real PostgreSQL + Flyway (duplicates ×3, void/orphan return before sale, post-close sale, offline + concurrent online double-spend, loyalty orders, rebuild hashes, append-only trigger) | 13 |
| REST API (MockMvc on real PostgreSQL: status codes, validation, `X-Served-By`, end-to-end flows) | 12 |
| Error-mapping (409 / 503 / 500) and loyalty-policy audit-log unit tests | 6 |

### 3. Run the 100,000-event chaos & invariant harness

`harness/` is a standalone Java 21 program (HTTP only; shares no code with `src/`). With the stack from step 1 running:

```bash
./harness/run_harness.sh              # 100,000 events, 8 writers, 50 RPS reads; exit code 0 only if every invariant passes
./harness/run_harness.sh --chaos      # additionally docker-kills and restarts pos-ledger-app-1-1 mid-run
./harness/run_harness.sh --help       # --events N --seed S --workers W --read-rps R --container NAME
```

It generates 88,000 unique + 12,000 (12%) exact-duplicate events shuffled over 48 h (3% orphan returns, voids before sales, 20 store outages flushed hours late, mid-run 02:00 day closes with late events still in flight, 40 gift cards spent at 2-5 offline stores while online redemptions race them, 200 loyalty accounts driven negative and back), replays them through simulated terminals that enforce the local $25 offline cap, and then checks the live API against an independent in-memory oracle. Verified result on a freshly built stack (this is the `--chaos` run, with `app-1` killed and restarted mid-run, exit code 0; the default run passes the same 9 checks):

```
#    Invariant                                                  Result
1    Store-day checksum vs independent oracle                   PASS
     30 store-days compared, 0 discrepancies (0 minor units)
3    Day-close immutability (late events -> adjustments only)   PASS
     18 closed store-days: 0 mutated; 4244 post-close events booked as forward adjustments
W    Assessment worked examples (p.6), exact values             PASS
     duplicate x3 counted once (+1250); void-before-sale net 0; orphan return parked then resolved
     (net 1500); Monday closed total 2750 unchanged with same close_hash; +450 adjustment booked
     Tuesday, linked to Monday; offline $25+$25 on $30 -> -2000 OVERDRAWN, overspend 2000 reported;
     online 2 x $20 on $30 -> 1 applied, 1 declined, balance 1000; loyalty 500-300-300 = -100
2    Read isolation under 50 RPS load                           PASS
     2557 reads (50.0/s); HTTP 5xx=0, I/O errors=0, partial-batch observations=0
4    Gift-card overspend bound (zero online overspend)          PASS
     40 cards: 128 racing online redemptions declined; 38 overdrawn, all flagged OVERDRAWN;
     max overspend 8900 <= offline terminals x 2500
+    Loyalty PN-counter convergence                             PASS
     200 accounts (82 ended negative), 0 mismatches vs oracle
+    Every parked VOID/RETURN resolved                          PASS
+    Exactly-once ingestion, zero lost batches                  PASS
     accepted 88000 (unique=88000), duplicates skipped 12000, lost batches=0
5    Deterministic rebuild SHA-256 proof                        PASS
     full rebuild and snapshot+tail rebuild both -> f80d4210f1d79931… matched=true
RESULT: PASS  (9/9 checks)  exit code 0
```

Each run prefixes its ids with a run id, so reruns against a non-empty database stay independent.

### 4. Tear down

```bash
docker compose down -v            # stop and remove containers + data volume
```

`--chaos` kills a replica while requests are in flight. Writes are retried by Nginx and the client (idempotent). A *read* already being streamed from the killed process can be cut off, because Nginx cannot fail over once response headers are sent (seen in 1 of 5 chaos runs), so in chaos mode the harness retries a transport-level read failure once, like any HTTP client, and reports how many it retried. HTTP 5xx are never retried, and without `--chaos` any transport error fails invariant 2.

## API reference

Base URL `http://localhost:8080`. Errors are RFC 7807 problem details: **400** validation / malformed body (including an attempt to inject `DAY_CLOSE`, or an amount/points value that is non-positive or above 10^12 minor units), **404** unknown id, **503** (+ `Retry-After`) when serialization retries are exhausted (the batch is idempotent, so just resend it). **409** is reserved for a domain-rule violation escaping the handlers; none occurs in normal flows, because a declined online gift-card redemption is *recorded* (`outcome=DECLINED`, `reason=INSUFFICIENT_FUNDS`) and answered `200`, never an error.

| Method & path | Purpose |
|---|---|
| `POST /api/v1/events/batch` | Ingest `{batchId, events:[{eventId, storeId, terminalId, seq, occurredAt, payload}]}` (≤ 1000). Payload `type`: `SALE`, `VOID`, `RETURN`, `GIFT_CARD_LOAD`, `GIFT_CARD_REDEEM` (`mode` ONLINE/OFFLINE), `LOYALTY_EARN`, `LOYALTY_BURN`. Returns `{batchId, acceptedCount, duplicateCount, parkedCount, instanceId}` |
| `GET /api/v1/stores/{storeId}/days/{businessDay}` | Status, `totalMinor`, `closeHash`, adjustments applied *to* the day and originating *from* it |
| `GET /api/v1/stores/{storeId}/totals` | All business days and the net total |
| `GET /api/v1/transactions/{txnId}` | Transaction status plus its event history |
| `GET /api/v1/gift-cards/{cardId}` | Balance, `overspendMinor` (the amount to report once offline stores sync), status (ACTIVE/OVERDRAWN/BLOCKED), cap, redemption history with shortfalls/flags |
| `GET /api/v1/loyalty/{customerId}` | `pTotal`, `nTotal`, `netBalance`, `policyStatus` (`FROZEN_NEGATIVE` when net < 0: offline burns are always accepted, the transition is logged as an alert, and earns lift it at net ≥ 0) |
| `GET /api/v1/exceptions` | Unresolved parked returns, OVERDRAWN cards, `CAP_EXCEEDED_OFFLINE` redemptions |
| `POST /api/v1/stores/{storeId}/days/{businessDay}/close` | Close a business day (idempotent; recorded as a `DAY_CLOSE` event) |
| `POST /api/v1/admin/snapshots` | Create a point-in-time snapshot (`stateHash`, `asOfGlobalPos`) |
| `POST /api/v1/admin/rebuild?useSnapshot=true\|false` | Rebuild projections from the log: `{beforeHash, afterHash, matched, eventsReplayed}` |
| `GET /actuator/health` | Liveness/readiness |

Business day = event time − 2 h (store time zone via `ledger.store-zone`, default UTC): `01:59:59` belongs to the previous day, `02:00:00` starts the next.

## Configuration

`INSTANCE_ID` (shown in `X-Served-By`), `SPRING_DATASOURCE_URL|USERNAME|PASSWORD`, `ledger.store-zone`, `POSTGRES_PORT` (host port for Postgres, default 5432). Schema is owned by Flyway (`V1__init_schema.sql`); Hibernate is `ddl-auto: validate`.

## Known limits and trade-offs

- **Single-node PostgreSQL is the write bottleneck.** Using one database as event store *and* projection store means an event and its effects commit in one ACID transaction (no dual writes, no outbox, no cross-system exactly-once), at the price of one write path and no independently scalable consumers. 50 RPS reads and ~2,000 events/s sustained writes were comfortable in testing.
- **Replay order vs. concurrent online gift-card races.** When two online redemptions race for the last dollars of a card, the live winner is whichever transaction takes the row lock first; a rebuild replays in `global_pos` order, which can pick a different winner / declined redemption. Balances, statuses and every hashed projection are identical either way (this is what the SHA-256 proof covers), but the per-redemption APPLIED/DECLINED tie-break is not guaranteed to be reproduced.
- **Offline gift-card overspend is bounded, not prevented, and the bound scales with the number of offline stores.** Each offline terminal enforces the $25 (`2500`, configurable per card) cap locally but cannot see other stores, so the worst case per card is *(number of terminals that accepted it offline) × cap − balance*: $20 for the worked example (two stores, $30 card) and at most 5 × $25 = $125 in the 2-5 store scenario. That is a provable bound only if the number of offline stores per card is bounded operationally; the ledger does not (cannot) enforce it. Every offline redemption is accepted (the customer already left) and the card is flagged `OVERDRAWN` with the exact `overspendMinor`. A lower cap cuts fraud exposure but declines more legitimate offline purchases (customer friction); a higher cap does the reverse. Making the limit independent of the store count needs balance leases (see below).
- **Snapshots and rebuilds briefly pause writes.** They take an exclusive PostgreSQL advisory lock (ingestion holds the shared one) so a snapshot can never miss an uncommitted lower-position event; a rebuild also replays the whole log in memory inside one transaction, so it is an operator action, not a hot path.
- **Contention shows up as 503 + retry.** Batches run at `SERIALIZABLE` and are retried up to 20 times with jittered backoff; under extreme contention the API answers 503 and the (idempotent) client resends.
- **`BLOCKED` gift cards** are honoured (online redemptions are declined with `CARD_BLOCKED`, offline ones are still recorded) but no endpoint sets that status; it is an operator/database action.
- **Fixed host port 8080.** Nginx is published as `8080:8080` in `docker-compose.yml`; if the port is taken, edit that mapping and pass `--base-url http://localhost:<port>` to the harness (only Postgres's host port is configurable, via `POSTGRES_PORT`).
- **Nginx resolves `app-1`/`app-2` once at startup.** A restarted container normally keeps its Docker network address, but a replica that comes back on a *different* address would not be picked up until Nginx is reloaded.
- Out of scope: authentication beyond network isolation, multi-currency, multi-region, per-store time zones.

## What I would do next with another week

1. **Balance leases (escrow) for gift cards:** let a terminal approve a card offline only against a lease granted by the ledger, with the sum of leases per card capped at `balance + limit`, so the overspend limit is independent of how many stores are offline.
2. **CDC / Kafka outbox streaming:** publish `event_log` (ordered by `global_pos`) through Debezium or an outbox relay so read models and analytics scale independently of the write path.
3. **Partition `event_log` by month** (and archive cold partitions) to keep the write path, indexes and replays fast as history grows; snapshots already bound replay length.
4. **Scheduled snapshot + shadow-rebuild verification worker:** nightly, rebuild into shadow tables off the hot path, compare SHA-256 against live, alert on drift, and only then promote the snapshot, so verification never needs the exclusive lock in production.
5. **Cryptographic terminal identity:** per-terminal signing keys with signed batches (and key rotation) so a compromised or cloned terminal cannot forge offline redemptions.
6. Smaller items: Nginx service discovery (DNS re-resolution), an operator endpoint to block/unblock cards, streaming/paged rebuild, per-store time zones, load-test the `max_fails`/retry tuning on multi-host deployments, and OpenAPI docs generated from the controllers.

## Repository layout

```
DESIGN.md · README.md · docker-compose.yml · Dockerfile · nginx.conf · pom.xml
src/main/java/com/aptos/ledger/{domain, application/{port,handler,service}, infrastructure/persistence, api, config}
src/main/resources/{application.yml, db/migration/V1__init_schema.sql}
src/test/java/com/aptos/ledger/{domain, integration, api}      # 68 tests
harness/                                                      # standalone 100k-event chaos + invariant harness
```
