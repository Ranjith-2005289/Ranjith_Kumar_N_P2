# DESIGN — Offline-First POS Ledger with Gift Card Protection

Java 21 · Spring Boot 3.4 · PostgreSQL 16 · Flyway · Docker Compose. Money is `BIGINT` minor units (no floats). API and run instructions: `README.md`.

## 1. The Hard Core

| # | Challenge | Solution |
|---|-----------|----------|
| a | **Exactly-once effects over at-least-once, out-of-order batches** | Terminal-generated `event_id`; `INSERT … ON CONFLICT DO NOTHING`, and **only newly inserted rows run handlers**, so duplicates have no effect. A VOID/RETURN that precedes its SALE is **parked** and resolved when the sale lands. |
| b | **02:00 business-day close immutability** | Business day = local time − 2h (`00:00–01:59` is the previous day). A `CLOSED` day is never updated; late or reversing events become signed **forward `day_adjustments`** on the earliest OPEN day (`origin_day` link). |
| c | **Bounded offline gift-card overspend vs. linearizable online redemption** | Online: `FOR UPDATE` row lock, `balance ≥ amount` or decline. Offline was already approved at the terminal, so it is **always accepted at sync**: balance may go negative, `shortfall_minor` records the deficit, card turns `OVERDRAWN` (online declined until reloaded). |
| d | **Order-independent loyalty + deterministic rebuilds** | EARN only grows `p_total`, BURN only `n_total` (once per deduped event): a PN-Counter, `net = P − N`. **Negative policy:** offline burns are always accepted, `net < 0` ⇒ `FROZEN_NEGATIVE` with an ALERT log, and earns lift it at `net ≥ 0`. Projections rebuild from `event_log ORDER BY global_pos`, verified by a canonical **SHA-256** state hash; `ledger_snapshots` allow snapshot + tail replay. |

## 2. Component Diagram

```
 POS Terminals (offline queue; retry a batch until 200)   harness/ (HTTP only: 100k events,
        │ POST /api/v1/events/batch  ◄─────────────────────  50 RPS reads, chaos kill, oracle)
 ┌──────▼─────────────────────┐ proxy_next_upstream error timeout 502 503 504
 │ Nginx :8080  round-robin   │ non_idempotent (safe: ingestion is idempotent)
 └──────┬──────────────┬──────┘
 ┌──────▼────┐   ┌─────▼─────┐  stateless Spring Boot (X-Served-By header)
 │  app-1    │   │  app-2    │  api → application → infrastructure(JDBC); domain = pure Java
 └──────┬────┘   └─────┬─────┘
 ┌──────▼──────────────▼─────────────────────────────────────┐
 │ PostgreSQL 16  Event store: event_log (append-only)       │
 │ Projections: transactions, parked_returns, store_days,    │
 │ day_adjustments, gift_cards, gift_card_redemptions,       │
 │ loyalty_accounts          Snapshot store: ledger_snapshots│
 └───────────────────────────────────────────────────────────┘
 Flyway V1__init_schema.sql runs at app start; Hibernate ddl-auto=validate
```

## 3. Data Model (Flyway `V1__init_schema.sql`)

| Table | Key columns / constraints |
|-------|---------------------------|
| `event_log` | `event_id UUID PK`, `batch_id`, `store_id`, `terminal_id`, `seq`, `event_type` (7 POS types + **DAY_CLOSE**), `payload JSONB`, `global_pos BIGSERIAL UNIQUE`; trigger blocks UPDATE/DELETE/TRUNCATE |
| `transactions` | `txn_id PK`, `business_day`, `amount_minor`, `status` COMPLETED/VOIDED/RETURNED |
| `parked_returns` | `event_id PK/FK`, `ref_txn_id`, `kind` VOID/RETURN, `resolved_at NULL` (partial index) |
| `store_days` | `PK(store_id, business_day)`, `status` OPEN/CLOSED, `total_minor`, `close_hash`; CLOSED ⇒ hash set |
| `day_adjustments` | `origin_day`, `applied_day ≥ origin_day`, signed `delta_minor`, `source_event_id UNIQUE FK` |
| `gift_cards` | `balance_minor` (< 0 only if OVERDRAWN/BLOCKED), `offline_cap_minor` = **2500**, `status`, `version` |
| `gift_card_redemptions` | `mode` ONLINE/OFFLINE, `outcome` APPLIED/DECLINED, `applied_minor + shortfall_minor = amount_minor`, `flag` (`CAP_EXCEEDED_OFFLINE`) |
| `loyalty_accounts` | `customer_id PK`, `p_total`, `n_total`, `policy_status` ACTIVE/FROZEN_NEGATIVE |
| `ledger_snapshots` | `as_of_global_pos`, `state_hash CHAR(64)`, `state JSONB` |

**DAY_CLOSE is an explicit `event_log` event** (id derived from store + day, so closing twice is a no-op): it has a fixed stream position and replays identically on rebuild.

## 4. Consistency Model

- **Atomic batch:** one `SERIALIZABLE` transaction per batch, retried whole on `40001`/`40P01` (≤ 20, jittered backoff), else **503 + Retry-After**. Gift cards touched are locked up front `ORDER BY card_id FOR UPDATE` (no card deadlocks).
- **Readers (50 RPS):** each query is one `REPEATABLE READ` read-only transaction: never half a batch.
- **Advisory lock:** ingestion holds `pg_advisory_xact_lock_shared`; snapshot/rebuild hold the exclusive one. `BIGSERIAL` commits out of order, so otherwise a snapshot at `max(global_pos)` could miss an uncommitted lower-position event. Cost: writes pause briefly.
- **Convergence:** offline data converges as a function of the event *set*. Online tie-breaks (who wins the last dollar) are order-sensitive; balances and statuses (what the hash covers) are not.

## 5. Failure Modes & Mitigations

| Failure | Mitigation |
|---------|-----------|
| **Duplicate event storms** | Dedup by `event_id`; replays return `duplicateCount`, never double-count. |
| **Void / orphan return before sale** | Parked; the sale resolves them (void ⇒ net $0; return ⇒ `+sale −return`). Unresolved ones show on `GET /exceptions`. |
| **Event after 02:00 close** | Closed day and `close_hash` untouched; delta booked as a forward adjustment (a void reverses against the sale's *original* day). |
| **Online vs. offline double-spend** | Row lock: of two concurrent $20 online redemptions on a $30 card exactly one wins. Offline always syncs: deficit recorded, `OVERDRAWN`, alert; one redemption above the cap is flagged `CAP_EXCEEDED_OFFLINE`. |
| **Replica crash mid-batch** | Rollback; Nginx retries on the survivor; idempotency makes that safe (verified: `app-1` killed mid-run, zero loss). |

## 6. Scope Cuts & Trade-offs

- **PostgreSQL as event store *and* projection DB (no Kafka):** append and projection update share one ACID transaction (no dual writes/outbox), fitting single-node Docker at 50 RPS. Cost: one write bottleneck; `global_pos` leaves a CDC path.
- **Offline cap $25 (`2500`) per card per terminal:** terminals cannot see each other, so two offline stores can each approve $25 on a $30 card. We accept both (the customer already left); worst-case loss is *offline terminals × cap* per card, with the exact `shortfall_minor` reported. Lower cap ⇒ less fraud, more declined offline purchases; higher ⇒ the reverse.
- **Nginx tuning (found by the harness):** `http_503` in `proxy_next_upstream` counts app 503s as upstream failures; at `max_fails=2` a burst ejected *both* healthy replicas. Now `max_fails=10`; `/api/v1/admin/` has a long timeout, no failover.
- **Residual risks:** the offline overspend bound scales with the number of offline stores (*terminals × $25 − balance*; balance leases would remove it); Nginx resolves `app-1`/`app-2` once at startup; Nginx is published on fixed host port 8080; replay can pick a different online-race winner (balances and hashes still match).
- **Cut:** auth, multi-currency, multi-region, `event_log` partitioning, per-store time zones.
