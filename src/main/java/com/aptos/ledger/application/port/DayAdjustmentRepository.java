package com.aptos.ledger.application.port;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public interface DayAdjustmentRepository {

    record DayAdjustment(UUID adjId, String storeId, LocalDate originDay, LocalDate appliedDay,
                         long deltaMinor, String reason, UUID sourceEventId) {}

    void insert(DayAdjustment adjustment);

    List<DayAdjustment> findByStore(String storeId);

    List<DayAdjustment> findByAppliedDay(String storeId, LocalDate appliedDay);

    List<DayAdjustment> findByOriginDay(String storeId, LocalDate originDay);
}
