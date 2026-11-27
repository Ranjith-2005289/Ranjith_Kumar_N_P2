# DESIGN — Offline-First POS Ledger with Gift Card Protection

Java 21 · Spring Boot 3.4 · PostgreSQL 16 · Flyway · Docker Compose. All money is `BIGINT` minor units (cents); no floats.

## 1. The Hard Core

| # | Challenge | How it is solved |
|---|-----------|------------------|
| a | **Exactly-once effects over at-least-once, out-of-order batches** | Each event has a terminal-generated `event_id`. Ingestion runs `INSERT … ON CONFLICT (event_id) DO NOTHING`; **only newly inserted rows dispatch handlers**, duplicates skip every side effect. Handlers are idempotent state machines, so arrival order cannot change the outcome. A VOID/RETURN that precedes its SALE is **parked** and resolved when the sale lands. |
| b | **02:00 business-day close immutability** | Business day = store-local time − 2h (`00:00–01:59` belongs to the previous day). A `CLOSED` day is never updated. Late or reversing events become signed **forward `day_adjustments`** booked on the store's earliest OPEN day, linked back via `origin_day`. |
| c | **Bounded offline gift-card overspend vs. linearizable online redemption** | Online: row lock (`FOR UPDATE`), `balance ≥ amount` or decline. Offline: already approved at the terminal, so it is **always accepted at sync**. The balance may go negative, `shortfall_minor` records the exact deficit, and the card flips to `OVERDRAWN`. Online redemptions are declined until a reload brings it back to ≥ 0. |
| d | **Order-independent loyalty + deterministic rebuilds** | `loyalty_accounts(p_total, n_total)`: EARN only grows P, BURN only grows N (atomic `ON CONFLICT DO UPDATE` add). Because `event_log` dedups first, this is an exact PN-Counter: `net = P − N` in any order; `net < 0 ⇒ FROZEN_NEGATIVE`. Read models are rebuildable from `event_log` (`ORDER BY global_pos`) and verified by a canonical **SHA-256** state hash; `ledger_snapshots` allow snapshot + tail replay. |

## 2. Component Diagram

```
 POS Terminals (online / offline queue; retry same batch until 200)
          │  HTTP  POST /api/v1/events/batch
          ▼
 ┌───────────────────────────┐  proxy_next_upstream error timeout 502 503 504 non_idempotent
 │ Nginx :8080  round-robin  │  (safe: every batch/event is idempotent)
 └─────────┬───────────┬─────┘
           ▼           ▼
   ┌────────────┐ ┌────────────┐   stateless; X-Served-By = INSTANCE_ID
   │ app-1      │ │ app-2      │   api → application(handlers, services, ports)
   │ Spring Boot│ │ Spring Boot│        → infrastructure(JDBC)   domain = pure Java
   └─────┬──────┘ └──────┬─────┘
         └───────┬───────┘
                 ▼
 ┌─────────────────────────────────────────────────────────────┐
 │ PostgreSQL 16                                               │
 │  Event store (append-only, trigger-guarded): event_log      │
 │  Projections: transactions, parked_returns, store_days,     │
 │    day_adjustments, gift_cards, gift_card_redemptions,      │
 │    loyalty_accounts          Snapshot store: ledger_snapshots│
 └─────────────────────────────────────────────────────────────┘
```

## 3. Data Model (Flyway `V1__init_schema.sql`)

| Table | Key columns / constraints |
|-------|---------------------------|
| `event_log` | `event_id UUID PK`, `batch_id`, `store_id`, `terminal_id`, `seq`, `event_type` (SALE, VOID, RETURN, GIFT_CARD_LOAD, GIFT_CARD_REDEEM, LOYALTY_EARN, LOYALTY_BURN, **DAY_CLOSE**), `occurred_at`, `received_at`, `payload JSONB`, `global_pos BIGSERIAL UNIQUE`. `BEFORE UPDATE/DELETE/TRUNCATE` trigger raises: append-only. |
| `transactions` | `txn_id PK`, `store_id`, `business_day`, `amount_minor`, `status` COMPLETED/VOIDED/RETURNED, `source_event_id FK` |
| `parked_returns` | `event_id PK/FK`, `ref_txn_id`, `kind` VOID/RETURN, `amount_minor`, `occurred_at`, `resolved_at NULL`; partial index on `ref_txn_id WHERE resolved_at IS NULL` |
| `store_days` | `PK(store_id, business_day)`, `status` OPEN/CLOSED, `total_minor`, `close_hash CHAR(64)`; CHECK: CLOSED ⇒ `closed_at` and `close_hash` set |
| `day_adjustments` | `adj_id` (derived from source event), `origin_day`, `applied_day ≥ origin_day`, `delta_minor` signed, `source_event_id UNIQUE FK` |
| `gift_cards` | `card_id PK`, `balance_minor` (may be < 0 only when OVERDRAWN/BLOCKED), `offline_cap_minor` default **2500**, `offline_spent_minor`, `status`, `version` |
| `gift_card_redemptions` | `event_id PK/FK`, `card_id FK`, `mode` ONLINE/OFFLINE, `outcome` APPLIED/DECLINED, `applied_minor + shortfall_minor = amount_minor` (declines are 0/0), `reason`, `flag` (`CAP_EXCEEDED_OFFLINE`) |
| `loyalty_accounts` | `customer_id PK`, `p_total`, `n_total` (monotonic), `policy_status` ACTIVE/FROZEN_NEGATIVE |
| `ledger_snapshots` | `snapshot_id PK`, `as_of_global_pos`, `state_hash CHAR(64)`, `state JSONB` |

**DAY_CLOSE is an explicit event in `event_log`** (id derived from store+day, so closing twice is a no-op). A close therefore has a fixed position in the stream and replays identically on rebuild. It can only be created via the admin endpoint; the batch endpoint rejects it with 400.

## 4. Consistency Model

- **Atomic batch:** one `@Transactional(isolation = SERIALIZABLE)` per batch (`BatchTransactionalProcessor`); `BatchIngestionService` retries the whole transaction on `40001`/`40P01` (≤ 20, exponential full-jitter backoff capped at 500 ms) and the API returns **503 + Retry-After** if retries are exhausted. A batch is applied entirely or not at all.
- **Readers (50 RPS):** every query runs in one `REPEATABLE READ` read-only transaction (a single snapshot), so a response never mixes two batches or half of one.
- **Lock ordering:** each batch first ensures and locks all touched gift cards `ORDER BY card_id FOR UPDATE`, avoiding card deadlocks; day rows lock on demand (deadlocks are retried).
- **Advisory lock:** ingestion takes `pg_advisory_xact_lock_shared(K)`; snapshot and rebuild take `pg_advisory_xact_lock(K)` (exclusive). `BIGSERIAL` values commit out of order, so without this a snapshot at `max(global_pos)` could miss an uncommitted lower-position event. Cost: ingestion pauses during a snapshot/rebuild.
- **Convergence:** offline batches converge as a function of the event *set* (parking + commutative PN-Counter). Online gift-card outcomes are inherently order-sensitive (who wins the last dollar); the state hash covers balances/status, not which redemption was declined.

## 5. Failure Modes & Mitigations

| Failure | Mitigation |
|---------|-----------|
| **Duplicate event storms** | `ON CONFLICT DO NOTHING` + "only new rows have effects"; replaying a batch returns `duplicateCount`, never double-counts. |
| **Void before sale** | Parked; the sale arrives, inserts as `VOIDED`, posts nothing (net $0). |
| **Orphan return before sale** | Parked; the sale posts `+amount` and then the resolved return posts `−amount`; unresolved ones appear on `GET /exceptions`. |
| **Event after 02:00 close** | Closed day untouched (total and `close_hash` unchanged); delta booked as a forward adjustment; a void of a closed-day sale reverses against the *original* day the same way. |
| **Online vs. offline double-spend** | Online path is serialized by row lock: exactly one of two concurrent $20 redemptions on a $30 card wins. Offline always syncs; deficit recorded, card `OVERDRAWN`, alert logged; a single offline redemption over the cap is flagged `CAP_EXCEEDED_OFFLINE`. |
| **Replica crash mid-batch** | Transaction rolls back; Nginx retries on the surviving replica (`proxy_next_upstream … non_idempotent`); idempotent ingestion makes the retry safe. Verified: with `app-1` stopped, all POSTs succeed on `app-2` with no loss or double count. |
| **Projection drift** | `POST /admin/rebuild` truncates projections, replays `event_log` through the same handler registry and returns `{beforeHash, afterHash, matched, eventsReplayed}`. |

## 6. Scope Cuts & Trade-offs

- **PostgreSQL as event store *and* projection DB (no Kafka):** event append and projection update commit in one ACID transaction, eliminating dual writes and outbox/exactly-once-across-systems work, and fitting the single-node Docker deployment at 50 RPS. Cost: a single write bottleneck and no independent consumers; `global_pos` leaves a clean CDC/Kafka path.
- **Offline cap: $25 (`2500`) per offline redemption/terminal, not a global guarantee.** Each offline terminal enforces the cap locally and cannot see other stores, so two stores can each approve $25 on a $30 card. We accept both (the customer already left with the goods): worst-case loss is *(offline stores × cap)* per card, surfaced as `OVERDRAWN` with the exact `shortfall_minor`. Lower cap ⇒ less fraud exposure but more declined legitimate offline purchases; higher ⇒ the reverse. `offline_cap_minor` is per card and configurable.
- **Nginx ejection tuning (found by the harness):** `http_503` in `proxy_next_upstream` makes nginx count an app-level 503 (contention) as an upstream failure; with `max_fails=2` a burst ejected *both* healthy replicas ("no live upstreams" 502s). Now `max_fails=10`, plus app retries 20x so 503 is rare. `/api/v1/admin/` has a 30-min timeout and no failover (rebuilds must not be re-sent).
- **Cut:** auth beyond network isolation, multi-currency, multi-region, partitioned `event_log`, per-store time zones (one zone, `ledger.store-zone`), streaming rebuild (replay is loaded in memory).

## 7. API (ISP-split controllers)

- **Write:** `POST /api/v1/events/batch` → `{batchId, acceptedCount, duplicateCount, parkedCount, instanceId}`; every response carries `X-Served-By`.
- **Read:** `GET /api/v1/stores/{id}/days/{day}`, `/stores/{id}/totals`, `/transactions/{id}`, `/gift-cards/{id}`, `/loyalty/{id}`, `/exceptions`.
- **Admin:** `POST /stores/{id}/days/{day}/close`, `POST /admin/snapshots`, `POST /admin/rebuild?useSnapshot=`.
- **Errors (RFC 7807):** 400 validation/malformed, 404 unknown id, 409 domain conflict, 503 retries exhausted.

## 8. Verification Harness (`harness/`, standalone Java 21, HTTP only)

`./harness/run_harness.sh [--chaos]`: generates 100,000 events (88,000 unique + 12% exact duplicates; shuffled over 48 h, 3% orphan returns, voids before sales, 20 store outages, 40 gift cards raced offline x2–5 stores and online, loyalty accounts driven negative and back), replays them via simulated terminals (local $25 cap) with 8 concurrent writers, a 50 RPS reader loop, mid-run day closes, a mid-run snapshot and optional replica kill; then an independent in-memory oracle checks store-day totals to the minor unit, day-close immutability, read isolation (atomic probe batches), gift-card bounds and the rebuild SHA-256 proof. Exit code 0 only if all pass.
