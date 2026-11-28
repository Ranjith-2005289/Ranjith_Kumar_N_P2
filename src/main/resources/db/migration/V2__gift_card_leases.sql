-- V2: store balance leases (escrow) = a hard, configurable per-card cap on offline overspend.
--
-- A card's "pool" is balance_minor + overspend_limit_minor. The ledger grants offline stores leases out of that pool
-- (granted_minor), never more than the pool minus what is still unspent in other leases, and an online redemption
-- may not eat into leased funds. A terminal that only spends within its lease therefore cannot push the card below
-- -overspend_limit_minor, however many stores are offline.
ALTER TABLE gift_cards
    ADD COLUMN overspend_limit_minor BIGINT NOT NULL DEFAULT 2500,
    ADD CONSTRAINT ck_gift_cards_overspend_limit CHECK (overspend_limit_minor >= 0);

CREATE TABLE gift_card_leases (
    card_id        VARCHAR(64) NOT NULL REFERENCES gift_cards (card_id),
    store_id       VARCHAR(64) NOT NULL,
    granted_minor  BIGINT      NOT NULL,
    used_minor     BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (card_id, store_id),
    CONSTRAINT ck_gcl_granted CHECK (granted_minor >= 0),
    CONSTRAINT ck_gcl_used    CHECK (used_minor >= 0 AND used_minor <= granted_minor)
);

-- Granting a lease is itself an event in the log (so rebuilds reproduce every grant at its exact position).
ALTER TABLE event_log DROP CONSTRAINT ck_event_log_type;
ALTER TABLE event_log ADD CONSTRAINT ck_event_log_type CHECK (event_type IN (
    'SALE', 'VOID', 'RETURN', 'GIFT_CARD_LOAD', 'GIFT_CARD_REDEEM',
    'LOYALTY_EARN', 'LOYALTY_BURN', 'DAY_CLOSE', 'GIFT_CARD_LEASE'));

-- Snapshots written before V2 do not know the new column/table; they are only an optimisation (a rebuild without a
-- snapshot replays the full log), so drop them rather than restore a stale shape.
DELETE FROM ledger_snapshots;
