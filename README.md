# Offline-First POS Ledger with Gift Card Protection

A grocery-chain POS ledger that ingests **at-least-once, out-of-order, offline-buffered event batches** and still produces exact, auditable, reproducible books: duplicate events never double-count, voids and returns may arrive before their sales, a business day closes at **02:00** and then never changes (late events become forward adjustments), gift cards are hard-capped offline (store balance leases) and linearizable online, and loyalty balances converge regardless of arrival order. Every read model can be rebuilt from the append-only event log and proven identical by a SHA-256 digest.

Java 21 · Spring Boot 3.4 · PostgreSQL 16 · Flyway · Nginx · Docker Compose.
Design rationale, data model, consistency model and failure modes: **[DESIGN.md](DESIGN.md)**.

## Architecture at a glance

```
terminals ──► Nginx :8080 ──► app-1 ─┐   (each replica also runs the 02:00 auto-close job)
 (offline      (round-robin,   app-2 ─┴──► PostgreSQL 16: event_log (append-only) + projections + snapshots
  queues)       idempotent failover)
harness/ ── HTTP only ──► Nginx   (100k-event load, 50 RPS reads, replica kill, independent oracle)
```

Layers (dependencies point inward): `api` → `application` (handlers, services, **ports**) → `domain` (pure Java 21, no framework imports apart from Jackson annotations on the event types); `infrastructure.persistence` implements the ports with JDBC.

## Requirement coverage

| Requirement (Problem 2) | How it is met | Evidence |
|---|---|---|
| Exactly-once effects, duplicates, out-of-order, 48 h late | `event_id` dedup (`ON CONFLICT DO NOTHING`); only newly inserted events run handlers | `LedgerWorkedExamplesTest`, harness invariant 1 and "exactly-once" |
| Orphan returns / voids parked and resolved | `parked_returns`, resolved when the sale lands | `AssessmentWorkedExamplesTest`, harness "parked" |
| 02:00 close, adjustments in the next open day, linked to the origin day | Automatic close job + `DAY_CLOSE` event; `day_adjustments(origin_day, applied_day)` | `DayAutoCloserTest`, harness invariant 3 |
| Offline gift cards with a configurable hard overspend limit; exact online redemption | Store balance leases out of `balance + overspend_limit`; online `FOR UPDATE` | `GiftCardLeaseTest`, `GiftCardOverspendLimitConfigTest`, harness invariant 4 |
| Loyalty converges, negative-balance policy | PN-Counter; `FROZEN_NEGATIVE` + alert log | `LoyaltyPNCounterTest`, harness loyalty check |
| Integer minor units; any read model rebuilt from the log | `BIGINT` money, append-only `event_log`; keyset-paged rebuild, SHA-256 state hash, snapshots | `KeysetRebuildTest`, harness invariant 5 |
| No query sees a partly applied batch (50 RPS) | One `SERIALIZABLE` write transaction per batch, `REPEATABLE READ` readers | harness invariant 2 |
| Two replicas, replica kill | Stateless replicas behind Nginx, idempotent retries | `./harness/run_harness.sh --chaos` |

### OOP, SOLID and patterns used

| Concept | Where |
|---|---|
| **Encapsulation** | `GiftCard` (balance, cap, limit and status change only through `load` / `redeemOnline` / `recordOfflineRedemption` / `changeOverspendLimit`), `LoyaltyPNCounter`, `RedemptionOutcome`. `Money` is an overflow-safe value object covered by unit tests; the ledger itself passes `long` minor units. |
| **Abstraction** | Repository **ports** in `application.port` (`EventStoreRepository`, `GiftCardRepository`, …); services depend on interfaces, JDBC lives behind them. |
| **Polymorphism** | Sealed `PosEvent` hierarchy of records (JSON-typed via `@JsonTypeInfo`) with exhaustive `switch`; one `EventHandler<T>` per event type. |
| **Inheritance / composition** | Small sealed/record hierarchies and exception types; behaviour is composed (handlers + services + ports) rather than inherited. |
| **S**ingle responsibility | One handler per event type; `DayClosePostingService` owns "post to open day or book an adjustment"; `BatchIngestionService` only retries, `BatchTransactionalProcessor` only applies. |
| **O**pen/closed | `EventHandlerRegistry` discovers all `EventHandler` beans by constructor injection: a new event type is a new class, no edits elsewhere. |
| **L**iskov | Every handler is substitutable behind `EventHandler<T>`; `PosEvent` subtypes are interchangeable in the pipeline. |
| **I**nterface segregation | 12 narrow ports (`TransactionRepository`, `GiftCardLeaseRepository`, `LedgerLockRepository`, …); separate write / read / admin controllers. |
| **D**ependency inversion | Application layer owns the ports; infrastructure implements them. |
| **Strategy + Factory** | `EventHandler<T>` strategies selected by `EventHandlerRegistry` (a dispatcher/factory keyed by event class). |
| **State** | `TransactionStatus` (COMPLETED → VOIDED/RETURNED), `StoreDayStatus` (OPEN → CLOSED), `GiftCardStatus`, `LoyaltyPolicyStatus`, each with explicit transition rules. |
| **Event sourcing + Memento** | Append-only `event_log` is the source of truth; `ledger_snapshots` are point-in-time mementos of the projections, enabling snapshot + tail rebuilds. |
| **Unit of Work** | One `SERIALIZABLE` transaction per batch (`BatchTransactionalProcessor`) applies event insert + all projection effects atomically. |

## Quick start

Prerequisites: Docker (running), JDK 21+, Maven 3.9+, `curl`, and free host ports 8080 (Nginx) and 5432 (PostgreSQL).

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

That day is in the past, so within ~30 s the built-in **automatic 02:00 close** job closes it (`status` flips to `CLOSED`, with a `DAY_CLOSE_REPORT storeId=… businessDay=… totalMinor=… closeHash=…` line in `docker compose logs app-1 app-2`). Set `LEDGER_AUTO_CLOSE_ENABLED=false` to turn the job off.

Keep the stack running for steps 2-3; the tear-down command is at the end of step 3.

### 2. Run the tests (112)

```bash
mvn clean test        # needs Docker running: integration tests start PostgreSQL 16 via Testcontainers (~1-2 min)
```

| Suite | Tests |
|---|---|
| Domain unit tests (`Money`, `BusinessDayResolver`, `GiftCard` incl. lease/escrow math, `LoyaltyPNCounter`, state/events) | 35 |
| Assessment page-6 worked examples, verbatim (`e-101` ×3, `v-7`/`s-40`, `r-9`/`s-55`, Monday close + `+450`, $30 card offline and online, `500-300-300`, totals-table SHA-256) | 8 |
| Worked examples against real PostgreSQL + Flyway (duplicates ×3, void/orphan return before sale, post-close sale, offline + concurrent online double-spend, loyalty orders, rebuild hashes, append-only trigger) | 13 |
| Gift-card leases: pool arithmetic, 5 offline stores never overspend more than the limit, flagged over-lease spend, legacy terminals, online cannot spend escrowed funds, idempotent + concurrent grants, rebuild, HTTP API | 17 |
| Configurable overspend limit (config default changes the enforced cap, per-card override on load, rebuild): no SQL involved | 5 |
| Immediate redemption outcomes in the batch response (concurrent $20 race, ordering, replay, validation) | 5 |
| Automatic 02:00 close: boundary, idempotency, `DAY_CLOSE_REPORT`, late event after auto-close, stale-backlog drain | 6 |
| Keyset-paged rebuild: disjoint ascending pages, same hash for every page size, snapshot + tail | 5 |
| REST API (MockMvc on real PostgreSQL: status codes, validation, `X-Served-By`, end-to-end flows) | 12 |
| Error-mapping (409 / 503 / 500) and loyalty-policy audit-log unit tests | 6 |

### 3. Run the 100,000-event chaos & invariant harness

`harness/` is a standalone Java 21 program (HTTP only; shares no code with `src/`). With the stack from step 1 running:

```bash
./harness/run_harness.sh              # 100,000 events, 8 writers, 50 RPS reads; exit code 0 only if every invariant passes
./harness/run_harness.sh --chaos      # additionally docker-kills and restarts pos-ledger-app-1-1 mid-run
./harness/run_harness.sh --help       # --events N --seed S --workers W --read-rps R --container NAME
```

It generates 88,000 unique + 12,000 (12%) exact-duplicate events shuffled over 48 h (3% orphan returns, voids before sales, 20 store outages flushed hours late, mid-run 02:00 day closes with late events still in flight, 40 gift cards spent at 2-5 offline stores that each lease balance from the ledger first, while online redemptions race them, 200 loyalty accounts driven negative and back), replays them through simulated terminals that only spend what their balance lease allows, and then checks the live API against an independent in-memory oracle. Verified result on a freshly built stack (this is the `--chaos` run, with `app-1` killed and restarted mid-run, exit code 0; the default run passes the same 9 checks):

```
#    Invariant                                                  Result
------------------------------------------------------------------------
1    Store-day checksum vs independent oracle                   PASS
     30 store-days compared, 0 discrepancies (0 minor units)
3    Day-close immutability (late events -> adjustments only)   PASS
     18 closed store-days: 0 mutated; 4120 post-close events booked as forward adjustments (Σ=29740243
     minor over 4120 adjustments); live reads saw 0 closed-day changes
W    Assessment worked examples (p.6), exact values             PASS
     duplicate x3 counted once (+1250) ok; void-before-sale net 0 ok; orphan return parked then resolved
     (net 1500) ok; Monday closed total 2750 unchanged with same close_hash ok; +450 adjustment booked
     Tuesday, linked to Monday ok; offline $25+$25 on $30 (two $25 leases) -> -2000 OVERDRAWN, overspend
     2000 <= limit 2500 reported ok; online 2 x $20 on $30 -> 1 applied, 1 declined, balance 1000 ok;
     loyalty 500-300-300 = -100 FROZEN_NEGATIVE ok [rebuild example: invariant 5]
2    Read isolation under 50 RPS load                           PASS
     2615 reads in 52s (50.0/s: 2233 OK, 382 404 before first write), 1046 probe-total samples; HTTP 5xx=0,
     I/O errors=0 (0 reads retried after the replica kill), partial-batch observations=0, non-monotonic=0
4    Gift-card overspend <= hard limit (leases; zero online overspend) PASS
     40 cards, 116 store leases granted as expected (max leased on a card 7500 <= balance + limit); 12100
     minor redeemed online (160 racing redemptions declined), 156200 offline accepted; 30 overdrawn, max
     overspend 2300 <= hard limit 2500; overdrawn flagged 30/30; violations=0
+    Loyalty PN-counter convergence                             PASS
     200 accounts (82 ended negative/FROZEN, 118 ACTIVE), 0 mismatches vs oracle
+    Every parked VOID/RETURN resolved                          PASS
     0 unresolved parked rows for this run; 5731 events were parked on arrival (void/return before sale)
+    Exactly-once ingestion, zero lost batches                  PASS
     sent 100000 events in 5474 batches: accepted 88000 (unique=88000), duplicates skipped 12000, lost
     batches=0, client retries=0
5    Deterministic rebuild SHA-256 proof                        PASS
     snapshot@149042 78a28fd0981df4dd…, then 45 tail events -> live state 818a5948e24f0b77…; full rebuild
     replayed 88179 events -> 818a5948e24f0b77… matched=true; snapshot+tail rebuild replayed 45 events ->
     818a5948e24f0b77… matched=true; before/after digests of every rebuild identical
------------------------------------------------------------------------
Traffic served by replica (X-Served-By): {app-1=3187, app-2=5333}
HTTP status histogram (all requests):    {200=8138, 404=382}
Run: 100,000 events sent (88,000 unique + 12,000 exact duplicates), 5,474 batches, 8 writer threads, 50 RPS read loop, 85.4s total

========================================================================
RESULT: PASS  (9/9 checks)  exit code 0
```

Each run prefixes its ids with a run id, so reruns against a non-empty database stay independent.

`--chaos` kills a replica while requests are in flight. Writes are retried by Nginx and the client (idempotent). A *read* already being streamed from the killed process can be cut off, because Nginx cannot fail over once response headers are sent (seen in 1 of 5 chaos runs), so in chaos mode the harness retries a transport-level read failure once, like any HTTP client, and reports how many it retried. HTTP 5xx are never retried, and without `--chaos` any transport error fails invariant 2.

### 4. Tear down

```bash
docker compose down -v            # stop and remove containers + data volume
```


## API reference

Base URL `http://localhost:8080`. Errors are RFC 7807 problem details: **400** validation / malformed body (including an attempt to inject the control events `DAY_CLOSE` or `GIFT_CARD_LEASE` into a batch, or an amount/points value that is non-positive or above 10^12 minor units), **404** unknown id, **503** (+ `Retry-After`) when serialization retries are exhausted (the batch is idempotent, so just resend it). **409** is reserved for a domain-rule violation escaping the handlers; none occurs in normal flows, because a declined online gift-card redemption is *recorded* (`outcome=DECLINED`, with reason `INSUFFICIENT_FUNDS`, `FUNDS_LEASED_TO_OFFLINE_STORES` or `CARD_BLOCKED`) and answered `200`, never an error.

| Method & path | Purpose |
|---|---|
| `POST /api/v1/events/batch` | Ingest `{batchId, events:[{eventId, storeId, terminalId, seq, occurredAt, payload}]}` (≤ 1000). Payload `type`: `SALE`, `VOID`, `RETURN`, `GIFT_CARD_LOAD`, `GIFT_CARD_REDEEM` (`mode` ONLINE/OFFLINE), `LOYALTY_EARN`, `LOYALTY_BURN`. Returns `{batchId, acceptedCount, duplicateCount, parkedCount, instanceId}` plus, only when the batch contains `GIFT_CARD_REDEEM` events, `redemptionOutcomes: [{eventId, cardId, outcome: APPLIED\|DECLINED, reason?, flag?, shortfallMinor, balanceMinor}]` in batch order: the till's immediate answer (e.g. `DECLINED` / `INSUFFICIENT_FUNDS`). A replayed event returns its original outcome; `balanceMinor` is the card balance when the batch committed. `GIFT_CARD_LOAD` accepts an optional `overspendLimitMinor` |
| `GET /api/v1/stores/{storeId}/days/{businessDay}` | Status, `totalMinor`, `closeHash`, adjustments applied *to* the day and originating *from* it |
| `GET /api/v1/stores/{storeId}/totals` | All business days and the net total |
| `GET /api/v1/transactions/{txnId}` | Transaction status plus its event history |
| `POST /api/v1/gift-cards/{cardId}/leases` | A store leases offline spending power before going offline. Body `{storeId, requestedMinor, requestId?}` (`requestId` makes a retry idempotent). Returns `{cardId, storeId, requestedMinor, leaseGrantedMinor, leaseUsedMinor, balanceMinor, overspendLimitMinor}`; `leaseGrantedMinor` is the store's total on the card, and may be less than requested (even 0) when the pool is used up |
| `GET /api/v1/gift-cards/{cardId}` | Balance, `overspendMinor` (the amount to report once offline stores sync), status (ACTIVE/OVERDRAWN/BLOCKED), cap, `overspendLimitMinor`, per-store `leases[{storeId, grantedMinor, usedMinor}]`, redemption history with shortfalls/flags |
| `GET /api/v1/loyalty/{customerId}` | `pTotal`, `nTotal`, `netBalance`, `policyStatus` (`FROZEN_NEGATIVE` when net < 0: offline burns are always accepted, the transition is logged as an alert, and earns lift it at net ≥ 0) |
| `GET /api/v1/exceptions` | Unresolved parked returns, OVERDRAWN cards, `CAP_EXCEEDED_OFFLINE` redemptions |
| `POST /api/v1/stores/{storeId}/days/{businessDay}/close` | Close a business day now (idempotent; recorded as a `DAY_CLOSE` event). The background job does this automatically at 02:00 |
| `POST /api/v1/admin/snapshots` | Create a point-in-time snapshot (`stateHash`, `asOfGlobalPos`) |
| `POST /api/v1/admin/rebuild?useSnapshot=true\|false` | Rebuild projections from the log, reading it in keyset pages: `{beforeHash, afterHash, matched, eventsReplayed}` |
| `GET /actuator/health` | Liveness/readiness |

Business day = event time − 2 h (store time zone via `ledger.store-zone`, default UTC): `01:59:59` belongs to the previous day, `02:00:00` starts the next.

**Automatic close.** Every `ledger.auto-close.interval-ms` (30 s) each replica closes all `OPEN` store-days older than the current business day through the same idempotent close path and logs one `DAY_CLOSE_REPORT` line per day; both replicas running it, or a manual close, is harmless. Closing a day opens the next one, so a store that was idle for N days is walked forward N days in a single run.

**Gift-card leases (the hard overspend cap).** A card's pool is `balance + overspend_limit` (`overspend_limit_minor`: the configured default `GIFT_CARD_OVERSPEND_LIMIT_MINOR`, 2500 unless changed; a `GIFT_CARD_LOAD` may carry its own `overspendLimitMinor`, honoured only until the first lease is granted). A store requests a lease while online; the ledger grants `min(requested, pool − unspent leases)` under the card's row lock. An offline terminal spends only inside its lease, so the card can never go below `−overspend_limit`, whatever the number of offline stores: with a $30 card, stores X and Y each get $25 and a third store gets $5. The worked example ($25 at each of two stores) ends at −$20, within the $25 limit. Online redemption stays exact and may not spend leased-but-unspent funds (declined with reason `FUNDS_LEASED_TO_OFFLINE_STORES`). A redemption that exceeds its lease, or that comes from a legacy terminal with no lease once the pool is exhausted, is still accepted (the goods already left) and flagged `CAP_EXCEEDED_OFFLINE`. Lease grants are events in the log, so rebuilds reproduce them.

## Configuration

| Setting (env var / property) | Default | Meaning |
|---|---|---|
| `INSTANCE_ID` | `local` | Replica name, returned in `X-Served-By` |
| `SPRING_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD` | local PostgreSQL | Database connection (set by `docker-compose.yml`) |
| `GIFT_CARD_OVERSPEND_LIMIT_MINOR` (`ledger.gift-card.default-overspend-limit-minor`) | `2500` | Hard offline overspend limit given to every new card (a load may override it per card) |
| `LEDGER_AUTO_CLOSE_ENABLED` | `true` | Run the automatic 02:00 close job |
| `LEDGER_AUTO_CLOSE_INTERVAL_MS` | `30000` | How often the close job runs |
| `ledger.rebuild.page-size` | `5000` | Events read per keyset page during a rebuild |
| `ledger.store-zone` | `UTC` | Time zone used to compute the business day |
| `POSTGRES_PORT` | `5432` | Host port published for PostgreSQL |

The schema is owned by Flyway (`V1__init_schema.sql`, `V2__gift_card_leases.sql`); Hibernate runs with `ddl-auto: validate`.

## Known limits and trade-offs

- **Single-node PostgreSQL is the write bottleneck.** Using one database as event store *and* projection store means an event and its effects commit in one ACID transaction (no dual writes, no outbox, no cross-system exactly-once), at the price of one write path and no independently scalable consumers. 50 RPS reads and ~2,000 events/s sustained writes were comfortable in testing.
- **Replay order vs. concurrent online gift-card races.** When two online redemptions race for the last dollars of a card, the live winner is whichever transaction takes the row lock first; a rebuild replays in `global_pos` order, which can pick a different winner / declined redemption. Balances, statuses and every hashed projection are identical either way (this is what the SHA-256 proof covers), but the per-redemption APPLIED/DECLINED tie-break is not guaranteed to be reproduced.
- **The overspend cap binds terminals that honour their lease.** The ledger grants leases out of `balance + overspend_limit`, so the sum of what compliant stores may spend can never push a card below `−$25`, for any number of offline stores (max seen in the 40-card harness run: $23). It cannot stop a terminal from selling beyond its lease, or a legacy terminal that never asked for one, because the goods have already left: such a redemption is accepted, flagged `CAP_EXCEEDED_OFFLINE`, and reported. The price of the guarantee is availability: later stores get a smaller lease (or none, and must decline offline at the till), and leased funds cannot be spent online until the stores sync. Leases do not expire yet (see next steps).
- **Snapshots and rebuilds briefly pause writes.** They take an exclusive PostgreSQL advisory lock (ingestion holds the shared one) so a snapshot can never miss an uncommitted lower-position event. A rebuild reads the log in keyset pages (`WHERE global_pos > cursor ORDER BY global_pos LIMIT 5000`), so event memory is O(page); it still runs as one transaction under the exclusive lock, and the state hash and snapshot are O(projection size). It is an operator action, not a hot path, and has not been timed at 10 million events.
- **Contention shows up as 503 + retry.** Batches run at `SERIALIZABLE` and are retried up to 20 times with jittered backoff; under extreme contention the API answers 503 and the (idempotent) client resends.
- **`BLOCKED` gift cards** are honoured (online redemptions are declined with `CARD_BLOCKED`, offline ones are still recorded) but no endpoint sets that status; it is an operator/database action.
- **Fixed host port 8080.** Nginx is published as `8080:8080` in `docker-compose.yml`; if the port is taken, edit that mapping and pass `--base-url http://localhost:<port>` to the harness (only Postgres's host port is configurable, via `POSTGRES_PORT`).
- **Auto-close and old data.** Days that already lie in the past (like the quick-start example) are closed by the job within one interval, and a store with a long gap is closed day by day in one run. The harness therefore simulates a far-future calendar (year 2099) so the live job never touches its days; the harness closes its own days at its virtual 02:00.
- **Nginx resolves `app-1`/`app-2` once at startup.** A restarted container normally keeps its Docker network address, but a replica that comes back on a *different* address would not be picked up until Nginx is reloaded.
- Out of scope: authentication beyond network isolation, multi-currency, multi-region, per-store time zones.

## What I would do next with another week

1. **Lease lifecycle:** expire unused leases (TTL) and let a store hand unspent balance back on reconnect, so escrow is released sooner and online customers are declined less; sign lease grants for the terminal to verify offline.
2. **CDC / Kafka outbox streaming:** publish `event_log` (ordered by `global_pos`) through Debezium or an outbox relay so read models and analytics scale independently of the write path.
3. **Partition `event_log` by month** (and archive cold partitions) to keep the write path, indexes and replays fast as history grows; snapshots already bound replay length.
4. **Scheduled snapshot + shadow-rebuild verification worker:** nightly, rebuild into shadow tables off the hot path, compare SHA-256 against live, alert on drift, and only then promote the snapshot, so verification never needs the exclusive lock in production.
5. **Cryptographic terminal identity:** per-terminal signing keys with signed batches (and key rotation) so a compromised or cloned terminal cannot forge offline redemptions.
6. Smaller items: Nginx service discovery (DNS re-resolution), an operator endpoint to block/unblock cards, per-store time zones, a timed rebuild benchmark at 10 million events, load-testing the `max_fails`/retry tuning on multi-host deployments, and OpenAPI docs generated from the controllers.

## Repository layout

```
DESIGN.md · README.md · docker-compose.yml · Dockerfile · nginx.conf · pom.xml
src/main/java/com/aptos/ledger/{domain, application/{port,handler,service}, infrastructure/persistence, api, config}
src/main/resources/{application.yml, db/migration/V1__init_schema.sql, V2__gift_card_leases.sql}
src/test/java/com/aptos/ledger/{domain, integration, api}      # 112 tests
harness/                                                      # standalone 100k-event chaos + invariant harness (see harness/README.md)
```
