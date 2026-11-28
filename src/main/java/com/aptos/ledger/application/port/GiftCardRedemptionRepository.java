package com.aptos.ledger.application.port;

import com.aptos.ledger.domain.RedemptionMode;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface GiftCardRedemptionRepository {

    enum Outcome { APPLIED, DECLINED }

    record RedemptionRow(UUID eventId, String cardId, String storeId, long amountMinor, RedemptionMode mode,
                         Outcome outcome, long appliedMinor, long shortfallMinor, String reason, String flag,
                         Instant occurredAt) {}

    void insert(RedemptionRow row);

    List<RedemptionRow> findByCard(String cardId);

    List<RedemptionRow> findByEventIds(Collection<UUID> eventIds);

    List<RedemptionRow> findByFlag(String flag);
}
