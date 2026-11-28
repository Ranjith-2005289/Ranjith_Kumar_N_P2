# DESIGN — Offline-First POS Ledger with Gift Card Protection

Java 21 · Spring Boot 3.4 · PostgreSQL 16 · Flyway · Nginx · Docker Compose. Money is `BIGINT` minor units. API and run steps: `README.md`.

## 1. The Hard Core

| # | Challenge | Solution |
|---|-----------|----------|
| a | **Exactly-once effects over at-least-once, out-of-order batches** | Terminal `event_id`; `INSERT … ON CONFLICT DO NOTHING`, and **only newly inserted rows run handlers**. A VOID/RETURN before its SALE is **parked** until the sale lands. |
| b | **02:00 day-close immutability** | Business day = local time − 2h. A scheduled job closes every OPEN day older than today (idempotent, logs `DAY_CLOSE_REPORT`). A `CLOSED` day never changes: late events become **forward `day_adjustments`** on the earliest OPEN day (`origin_day` link). |
| c | **Hard-capped offline gift-card overspend, exact online redemption** | **Store balance leases (escrow):** pool = `balance + overspend_limit` ($25 default, configurable). A store leases `min(request, pool − unspent leases)` before going offline and spends only that, so total overspend ≤ limit for any number of stores. Online: `FOR UPDATE`, `balance ≥ amount`, never leased funds. Spending beyond a lease (or by a legacy terminal) is **accepted**, the customer left, but flagged `CAP_EXCEEDED_OFFLINE`; the card turns `OVERDRAWN`. |
| d | **Order-independent loyalty, deterministic rebuilds** | EARN grows `p_total`, BURN `n_total`: a PN-Counter, `net = P − N`. **Negative policy:** burns are always accepted, `net < 0` ⇒ `FROZEN_NEGATIVE` + ALERT log, earns lift it at `net ≥ 0`. Projections rebuild from `event_log ORDER BY global_pos` in keyset pages (O(page) memory), proven by a **SHA-256** state hash; snapshots allow snapshot + tail replay. |

## 2. Component Diagram

```
 POS terminals (offline queues) + harness/ (HTTP only: 100k events, 50 RPS reads, chaos kill)
        │ POST /api/v1/events/batch
 ┌──────▼─────────────────────┐ proxy_next_upstream error timeout 502 503 504
 │ Nginx :8080  round-robin   │ non_idempotent (safe: ingestion is idempotent)
 └───┬────────────────┬───────┘
 ┌───▼──────────┐ ┌───▼──────────┐ stateless Spring Boot: api → application →
 │ app-1 + job  │ │ app-2 + job  │ infrastructure (JDBC); domain = pure Java;
 └───┬──────────┘ └───┬──────────┘ Flyway V1, V2 at start; job = 02:00 auto-close
 ┌───▼────────────────▼───────────────────────────────────────┐
 │ PostgreSQL 16: event_log (append-only) | projections:      │
 │ transactions, parked_returns, store_days, day_adjustments, │
 │ gift_cards, gift_card_leases, gift_card_redemptions,       │
 │ loyalty_accounts | ledger_snapshots                        │
 └────────────────────────────────────────────────────────────┘
```

## 3. Data Model (Flyway `V1__init_schema.sql`, `V2__gift_card_leases.sql`)

| Table | Key columns / constraints |
|-------|---------------------------|
| `event_log` | `event_id UUID PK`, `store_id`, `seq`, `event_type` (7 POS types + `DAY_CLOSE`, `GIFT_CARD_LEASE`), `payload JSONB`, `global_pos BIGSERIAL`; trigger blocks UPDATE/DELETE/TRUNCATE |
| `transactions`, `parked_returns` | `txn_id PK`, `business_day`, `amount_minor`, `status`; `event_id PK/FK`, `ref_txn_id`, `resolved_at` |
| `store_days`, `day_adjustments` | `PK(store_id, business_day)`, `total_minor`, `close_hash` (CLOSED ⇒ set); `origin_day`, `applied_day ≥ origin_day`, `source_event_id UNIQUE FK` |
| `gift_cards`, `gift_card_leases` | `balance_minor` (< 0 only if OVERDRAWN/BLOCKED), `offline_cap_minor`, `overspend_limit_minor` (2500); `PK(card_id, store_id)`, `granted_minor`, `used_minor ≤ granted` |
| `gift_card_redemptions`, `loyalty_accounts`, `ledger_snapshots` | `outcome` APPLIED/DECLINED, `applied + shortfall = amount`, `flag`; `p_total`, `n_total`; `as_of_global_pos`, `state_hash` |

Day closes (id from store + day) and lease grants are events in `event_log`, so a rebuild replays them in place.

## 4. Consistency Model

- **Atomic batch:** one `SERIALIZABLE` transaction per batch, retried whole on `40001`/`40P01` (≤ 20, jittered), else **503 + Retry-After**. Cards are locked up front `ORDER BY card_id FOR UPDATE`; handlers that read card state also write it, so commit order = log order.
- **Readers (50 RPS):** one `REPEATABLE READ` read-only transaction per query, never half a batch.
- **Advisory lock:** ingestion takes `pg_advisory_xact_lock_shared`, snapshot/rebuild the exclusive one (`BIGSERIAL` commits out of order, so a snapshot could miss a lower uncommitted event). Writes pause briefly.
- **Convergence:** offline data depends only on the event *set*; the online last-dollar winner is order-sensitive, balances and statuses (the hash) are not.

## 5. Failure Modes & Mitigations

| Failure | Mitigation |
|---------|-----------|
| **Duplicates; void / orphan return first** | Dedup by `event_id`; returns and voids are parked until the sale lands (void ⇒ net $0); unresolved ones show on `GET /exceptions`. |
| **Event after 02:00 close** | Closed day untouched; the delta is a forward adjustment. |
| **Offline double-spend** | Leases cap the total at `balance + limit`: on a $30 card a third store gets $5, a fourth $0 (declined at the till: the friction cost). |
| **Replica crash mid-batch** | Rollback; Nginx retries on the survivor (idempotent). Both replicas run the close job; closing twice is a no-op. |

## 6. Scope Cuts, Trade-offs & Residual Risks

- **PostgreSQL as event store *and* projection DB (no Kafka):** one ACID transaction, no outbox. Cost: one write bottleneck; `global_pos` leaves a CDC path.
- **Leases trade availability for safety:** escrowed funds cannot be spent online and later stores may get less than asked. The cap binds terminals that honour their lease; a non-compliant one is flagged, not prevented (the purchase already happened).
- **Residual risks:** Nginx resolves `app-1`/`app-2` once at startup and uses fixed host port 8080; a rebuild is one transaction holding the exclusive lock; snapshot and hash are O(projection size). **Cut:** auth, multi-currency, multi-region, log partitioning, per-store time zones.
