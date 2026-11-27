-- V1: initial schema. Flyway is the sole schema authority (spring.jpa.hibernate.ddl-auto=validate).
-- All money columns are BIGINT minor units (cents).

-- ---------------------------------------------------------------------------
-- event_log: append-only event store
-- ---------------------------------------------------------------------------
CREATE TABLE event_log (
    event_id     UUID         PRIMARY KEY,
    batch_id     UUID         NOT NULL,
    store_id     VARCHAR(64)  NOT NULL,
    terminal_id  VARCHAR(64)  NOT NULL,
    seq          BIGINT       NOT NULL,
    event_type   VARCHAR(32)  NOT NULL,
    occurred_at  TIMESTAMPTZ  NOT NULL,
    received_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    payload      JSONB        NOT NULL,
    global_pos   BIGSERIAL    UNIQUE NOT NULL,
    CONSTRAINT ck_event_log_type CHECK (event_type IN (
        'SALE', 'VOID', 'RETURN', 'GIFT_CARD_LOAD', 'GIFT_CARD_REDEEM',
        'LOYALTY_EARN', 'LOYALTY_BURN', 'DAY_CLOSE'))
);

CREATE INDEX ix_event_log_batch    ON event_log (batch_id);
CREATE INDEX ix_event_log_terminal ON event_log (store_id, terminal_id, seq);
CREATE INDEX ix_event_log_occurred ON event_log (store_id, occurred_at);

CREATE FUNCTION prevent_event_log_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'event_log is append-only: % is not permitted', TG_OP
        USING ERRCODE = 'restrict_violation';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_event_log_no_update_delete
    BEFORE UPDATE OR DELETE ON event_log
    FOR EACH ROW EXECUTE FUNCTION prevent_event_log_mutation();

CREATE TRIGGER trg_event_log_no_truncate
    BEFORE TRUNCATE ON event_log
    FOR EACH STATEMENT EXECUTE FUNCTION prevent_event_log_mutation();

-- ---------------------------------------------------------------------------
-- transactions
-- ---------------------------------------------------------------------------
CREATE TABLE transactions (
    txn_id           VARCHAR(64) PRIMARY KEY,
    store_id         VARCHAR(64) NOT NULL,
    business_day     DATE        NOT NULL,
    amount_minor     BIGINT      NOT NULL,
    status           VARCHAR(24) NOT NULL,
    source_event_id  UUID        NOT NULL REFERENCES event_log (event_id),
    CONSTRAINT ck_transactions_status CHECK (status IN ('COMPLETED', 'VOIDED', 'RETURNED'))
);

CREATE INDEX ix_transactions_store_day ON transactions (store_id, business_day);

-- ---------------------------------------------------------------------------
-- parked_returns: voids/returns that arrived before their sale
-- ---------------------------------------------------------------------------
CREATE TABLE parked_returns (
    event_id      UUID        PRIMARY KEY REFERENCES event_log (event_id),
    ref_txn_id    VARCHAR(64) NOT NULL,
    store_id      VARCHAR(64) NOT NULL,
    kind          VARCHAR(16) NOT NULL,
    amount_minor  BIGINT      NOT NULL,
    occurred_at   TIMESTAMPTZ NOT NULL,
    parked_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at   TIMESTAMPTZ NULL,
    CONSTRAINT ck_parked_returns_kind CHECK (kind IN ('VOID', 'RETURN'))
);

CREATE INDEX ix_parked_returns_unresolved ON parked_returns (ref_txn_id) WHERE resolved_at IS NULL;

-- ---------------------------------------------------------------------------
-- store_days: business-day close (02:00); CLOSED days are immutable
-- ---------------------------------------------------------------------------
CREATE TABLE store_days (
    store_id      VARCHAR(64) NOT NULL,
    business_day  DATE        NOT NULL,
    status        VARCHAR(16) NOT NULL,
    opened_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    closed_at     TIMESTAMPTZ NULL,
    total_minor   BIGINT      NOT NULL DEFAULT 0,
    close_hash    CHAR(64)    NULL,
    PRIMARY KEY (store_id, business_day),
    CONSTRAINT ck_store_days_status CHECK (status IN ('OPEN', 'CLOSED')),
    CONSTRAINT ck_store_days_closed CHECK (
        (status = 'OPEN'   AND closed_at IS NULL) OR
        (status = 'CLOSED' AND closed_at IS NOT NULL AND close_hash IS NOT NULL))
);

-- ---------------------------------------------------------------------------
-- day_adjustments: forward adjustment entries for events landing after close
-- ---------------------------------------------------------------------------
CREATE TABLE day_adjustments (
    adj_id           UUID         PRIMARY KEY,
    store_id         VARCHAR(64)  NOT NULL,
    origin_day       DATE         NOT NULL,
    applied_day      DATE         NOT NULL,
    delta_minor      BIGINT       NOT NULL,
    reason           VARCHAR(128) NOT NULL,
    source_event_id  UUID         UNIQUE NOT NULL REFERENCES event_log (event_id),
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ck_day_adjustments_forward CHECK (applied_day >= origin_day)
);

CREATE INDEX ix_day_adjustments_origin  ON day_adjustments (store_id, origin_day);
CREATE INDEX ix_day_adjustments_applied ON day_adjustments (store_id, applied_day);

-- ---------------------------------------------------------------------------
-- gift_cards: several offline stores may each spend up to the per-terminal cap during one outage, so the balance
-- may go negative (OVERDRAWN); the deficit is reported via gift_card_redemptions.shortfall_minor.
-- ---------------------------------------------------------------------------
CREATE TABLE gift_cards (
    card_id              VARCHAR(64) PRIMARY KEY,
    balance_minor        BIGINT      NOT NULL,
    offline_cap_minor    BIGINT      NOT NULL DEFAULT 2500,
    offline_spent_minor  BIGINT      NOT NULL DEFAULT 0,
    status               VARCHAR(24) NOT NULL DEFAULT 'ACTIVE',
    version              BIGINT      NOT NULL DEFAULT 0,
    CONSTRAINT ck_gift_cards_status  CHECK (status IN ('ACTIVE', 'OVERDRAWN', 'BLOCKED')),
    CONSTRAINT ck_gift_cards_cap     CHECK (offline_cap_minor >= 0),
    CONSTRAINT ck_gift_cards_spent   CHECK (offline_spent_minor >= 0),
    CONSTRAINT ck_gift_cards_overdrawn CHECK (balance_minor >= 0 OR status IN ('OVERDRAWN', 'BLOCKED'))
);

-- ---------------------------------------------------------------------------
-- gift_card_redemptions
-- ---------------------------------------------------------------------------
CREATE TABLE gift_card_redemptions (
    event_id         UUID        PRIMARY KEY REFERENCES event_log (event_id),
    card_id          VARCHAR(64) NOT NULL REFERENCES gift_cards (card_id),
    store_id         VARCHAR(64) NOT NULL,
    amount_minor     BIGINT      NOT NULL,
    mode             VARCHAR(16) NOT NULL,
    outcome          VARCHAR(16) NOT NULL,
    applied_minor    BIGINT      NOT NULL,
    shortfall_minor  BIGINT      NOT NULL,
    reason           VARCHAR(64) NULL,   -- decline reason
    flag             VARCHAR(32) NULL,   -- e.g. CAP_EXCEEDED_OFFLINE
    occurred_at      TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_gcr_mode      CHECK (mode IN ('ONLINE', 'OFFLINE')),
    CONSTRAINT ck_gcr_outcome   CHECK (outcome IN ('APPLIED', 'DECLINED')),
    CONSTRAINT ck_gcr_amount    CHECK (amount_minor > 0),
    CONSTRAINT ck_gcr_split     CHECK (applied_minor >= 0 AND shortfall_minor >= 0 AND (
        (outcome = 'APPLIED'  AND applied_minor + shortfall_minor = amount_minor) OR
        (outcome = 'DECLINED' AND applied_minor = 0 AND shortfall_minor = 0)))
);

CREATE INDEX ix_gcr_card ON gift_card_redemptions (card_id, occurred_at);

-- ---------------------------------------------------------------------------
-- loyalty_accounts: PN-Counter. Because event_log dedups every event_id before
-- effects apply, += on p_total (EARN) / n_total (BURN) is commutative and exact;
-- net balance = p_total - n_total regardless of arrival order.
-- ---------------------------------------------------------------------------
CREATE TABLE loyalty_accounts (
    customer_id    VARCHAR(64) PRIMARY KEY,
    p_total        BIGINT      NOT NULL DEFAULT 0,
    n_total        BIGINT      NOT NULL DEFAULT 0,
    policy_status  VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_loyalty_monotonic CHECK (p_total >= 0 AND n_total >= 0),
    CONSTRAINT ck_loyalty_policy    CHECK (policy_status IN ('ACTIVE', 'FROZEN_NEGATIVE'))
);

-- ---------------------------------------------------------------------------
-- ledger_snapshots
-- ---------------------------------------------------------------------------
CREATE TABLE ledger_snapshots (
    snapshot_id       UUID        PRIMARY KEY,
    as_of_global_pos  BIGINT      NOT NULL,
    state_hash        CHAR(64)    NOT NULL,
    state             JSONB       NOT NULL,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX ix_ledger_snapshots_pos ON ledger_snapshots (as_of_global_pos DESC);
