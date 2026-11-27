# DESIGN — Offline-First POS Ledger with Gift Card Protection

Java 21 · Spring Boot 3.4 · PostgreSQL 16 · Flyway · Docker Compose. All money is `BIGINT` minor units (cents); no floats anywhere.

## 1. The Hard Core

| # | Challenge | Core idea |
|---|-----------|-----------|
| a | **Exactly-once effects over at-least-once, out-of-order batches** | Every event carries a terminal-generated `event_id` (UUID) and `(terminal_id, seq)`. Ingestion does `INSERT … ON CONFLICT (event_id) DO NOTHING`; only rows actually inserted trigger projection effects. Effects are pure functions of the event set, never of arrival order. Voids/returns that arrive before their sale are **parked** and resolved when the sale lands. |
| b | **02:00 business-day close immutability** | A `store_day` is `OPEN → CLOSED`. A closed day's totals are never updated. Late events (by business timestamp) become signed **forward adjustment entries** in the *current open* day, linked to the original day. Audit trail: original + adjustments always reconcile to truth. |
| c | **Bounded offline gift-card overspend vs. linearizable online redemption** | Online: `SELECT … FOR UPDATE` on the card row, balance check, debit — linearizable. Offline: terminals may approve locally only up to a per-card cap (**2500 minor units/$25**, cumulative per card per sync window) and a per-store exposure limit. On sync, offline redemptions are applied in `(occurred_at, event_id)` order; any shortfall is recorded as a **bounded loss** (balance may go negative to `-cap`, flagged `OVERDRAWN`), never silently dropped. |
| d | **Order-independent loyalty + deterministic rebuilds** | Loyalty points are a **PN-Counter** CRDT (per-terminal `P` and `N` vectors; value = ΣP − ΣN; merge = element-wise `max`), so replay order and duplicates cannot change the result. Read models are rebuildable from `event_log` and verified by a **SHA-256 digest** over canonically-sorted rows; `ledger_snapshots` store `(as_of_event_id, state_hash)` so rebuild = latest snapshot + tail replay, and must hash-equal a full replay. |

## 2. Component Diagram

```
 ┌────────────────────┐   HTTPS (batches of events, idempotent retries)
 │ POS Terminals      │──────────────┐
 │  • online          │              ▼
 │  • offline (local  │      ┌────────────────┐
 │    queue + caps)   │      │ Nginx :8080    │  round-robin, retry on 502/503
 └────────────────────┘      │ Load Balancer  │
                             └───────┬────────┘
                       ┌─────────────┴─────────────┐
                       ▼                           ▼
              ┌─────────────────┐         ┌─────────────────┐
              │ Spring Boot     │         │ Spring Boot     │   stateless;
              │ app-1           │         │ app-2           │   no sticky sessions
              └────────┬────────┘         └────────┬────────┘
                       └─────────────┬─────────────┘
                                     ▼
              ┌──────────────────────────────────────────────┐
              │ PostgreSQL 16 (single source of truth)        │
              │  Append-only Event Store : event_log          │
              │  Projection Read Models  : transactions,      │
              │    parked_returns, store_days, day_adjustments│
              │    gift_cards, gift_card_redemptions,         │
              │    loyalty_pn_counters                        │
              │  Snapshot Store          : ledger_snapshots   │
              └──────────────────────────────────────────────┘
```

## 3. Data Model (all `*_minor` columns `BIGINT`)

| Table | Key columns / constraints |
|-------|---------------------------|
| `event_log` | `event_id UUID PK`, `store_id`, `terminal_id`, `seq`, `type` (SALE/VOID/RETURN/GC_REDEEM/GC_LOAD/LOYALTY), `occurred_at`, `received_at`, `payload JSONB`, `batch_id`, `global_pos BIGSERIAL UNIQUE`. Append-only: `UPDATE/DELETE` revoked + trigger guard. |
| `transactions` | `txn_id PK`, `store_id`, `business_day`, `amount_minor`, `status` (COMPLETED/VOIDED/RETURNED), `source_event_id FK` |
| `parked_returns` | `event_id PK`, `ref_txn_id`, `kind` (VOID/RETURN), `amount_minor`, `parked_at`, `resolved_at NULL` — index on `ref_txn_id WHERE resolved_at IS NULL` |
| `store_days` | `(store_id, business_day) PK`, `status` OPEN/CLOSED, `opened_at`, `closed_at`, `total_minor`, `close_hash` |
| `day_adjustments` | `adj_id PK`, `store_id`, `origin_day`, `applied_day`, `delta_minor` (signed), `reason`, `source_event_id UNIQUE` |
| `gift_cards` | `card_id PK`, `balance_minor`, `offline_cap_minor DEFAULT 2500`, `offline_spent_minor`, `status` (ACTIVE/OVERDRAWN/BLOCKED), `version` |
| `gift_card_redemptions` | `event_id PK`, `card_id FK`, `amount_minor`, `mode` ONLINE/OFFLINE, `applied_minor`, `shortfall_minor`, `occurred_at` |
| `loyalty_pn_counters` | `(customer_id, terminal_id) PK`, `p BIGINT`, `n BIGINT` (monotonic; merge via `GREATEST`) |
| `ledger_snapshots` | `snapshot_id PK`, `as_of_global_pos`, `state_hash CHAR(64)` (SHA-256), `state JSONB`, `created_at` |

## 4. Consistency Model

- **Atomic batch ingestion:** one `@Transactional(isolation = SERIALIZABLE)` per batch: event insert + projections + parked-item resolution + day-close checks commit together or not at all. Readers (50 RPS, `READ COMMITTED`/snapshot reads on projections) see either the whole batch or none — never a partial one.
- **Row locks:** `SELECT … FOR UPDATE` on `gift_cards` (always in ascending `card_id` order to prevent deadlocks) and on the `store_days` row (serialises ingestion vs. the 02:00 close). Serialization failures (`40001`) retry with jittered backoff (bounded, 3×).
- **Offline batches:** causally ordered per terminal by `seq` (gaps held in `parked`), eventually convergent across terminals; the result is a deterministic function of the event *set*.
- **Loyalty:** commutative/idempotent PN-Counter merge — no locks, no ordering requirement.
- **Gift cards:** linearizable online; bounded-stale offline (staleness ≤ cap per card).

## 5. Failure Modes & Mitigations

| Failure | Mitigation |
|---------|-----------|
| **Duplicate event storms** | `event_id` PK + `ON CONFLICT DO NOTHING`; effects fire only on rows inserted; batch-level replay returns the original receipt (`batch_id` idempotency). |
| **Void arrives before sale** | Row in `parked_returns`; sale ingestion looks up parked rows by `ref_txn_id` in the same transaction and applies them. Never lost, never double-applied. |
| **Orphan return before sale** | Same parking path; if unresolved after a TTL it surfaces on an operator exception report (never auto-refunded). |
| **Events after 02:00 close** | Closed day is immutable; delta becomes a `day_adjustments` row in the open day with `origin_day` back-reference. |
| **Online vs. offline gift-card double-spend** | Online path locks the row; offline spend bounded by cap + store exposure limit; reconciliation records `shortfall_minor`, flags `OVERDRAWN`, blocks further offline use. |
| **Replica crash mid-batch** | Transaction rolls back wholly; terminal retries (idempotent) through Nginx to the other replica (`proxy_next_upstream`). No in-memory state to recover. |
| **Snapshot/rebuild drift** | Nightly job rebuilds into shadow tables, compares SHA-256 against live; mismatch alerts and blocks snapshot promotion. |

## 6. Deliberate Scope Cuts & Trade-offs

- **PostgreSQL as event store *and* projection DB (no Kafka):** event append and projection update share one ACID transaction, eliminating dual-write/outbox complexity and exactly-once-across-systems problems. It fits the single-node Docker deployment and 50 RPS target with large headroom. Cost: no independent consumer scaling and a single write bottleneck; the append-only `global_pos` ordering leaves a clean path to CDC/Kafka later.
- **Offline spend cap (2500 minor units / $25 per card) + store exposure limit:** a *customer-friction vs. fraud-risk* dial. A lower cap bounds worst-case loss per card (and per store: cap × active cards) but declines legitimate larger purchases while offline; a higher cap improves checkout success but widens the double-spend window. $25 is chosen so expected loss stays small relative to a card's typical balance, with the store limit as a hard backstop.
- **Cut:** multi-region replication, real-time fraud scoring, authN/Z beyond terminal API keys, partitioned `event_log`, and multi-currency (single currency, minor units only).
