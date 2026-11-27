package com.aptos.ledger.application.service;

import com.aptos.ledger.application.port.DayAdjustmentRepository;
import com.aptos.ledger.application.port.DayAdjustmentRepository.DayAdjustment;
import com.aptos.ledger.application.port.StoreDayRepository;
import com.aptos.ledger.application.port.StoreDayRepository.StoreDayRow;
import com.aptos.ledger.domain.StoreDayStatus;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Posts a monetary delta to a business day. OPEN day: added to its total. CLOSED day (or implicitly closed because
 * a later day is closed): the closed day is never touched; a forward {@code day_adjustments} entry is booked on the
 * store's current OPEN day, linked back to {@code origin_day}.
 * Must run inside the batch transaction.
 */
@Service
public class DayClosePostingService {

    private final StoreDayRepository storeDays;
    private final DayAdjustmentRepository adjustments;

    public DayClosePostingService(StoreDayRepository storeDays, DayAdjustmentRepository adjustments) {
        this.storeDays = storeDays;
        this.adjustments = adjustments;
    }

    public void post(String storeId, LocalDate originDay, long deltaMinor, UUID sourceEventId, String reason) {
        if (deltaMinor == 0) {
            return;
        }
        Optional<StoreDayRow> row = storeDays.findForUpdate(storeId, originDay);
        boolean closed = row.map(r -> r.status() == StoreDayStatus.CLOSED)
                .orElseGet(() -> storeDays.existsClosedAfter(storeId, originDay));
        if (!closed) {
            if (row.isEmpty()) {
                storeDays.ensureOpen(storeId, originDay);
            }
            storeDays.addToTotal(storeId, originDay, deltaMinor);
            return;
        }
        LocalDate applied = storeDays.findEarliestOpenAfter(storeId, originDay).orElseGet(() -> {
            LocalDate base = storeDays.findMaxClosedDay(storeId).filter(d -> d.isAfter(originDay)).orElse(originDay);
            LocalDate next = base.plusDays(1);
            storeDays.ensureOpen(storeId, next);
            return next;
        });
        storeDays.findForUpdate(storeId, applied);
        storeDays.addToTotal(storeId, applied, deltaMinor);
        adjustments.insert(new DayAdjustment(adjustmentId(sourceEventId), storeId, originDay, applied,
                deltaMinor, reason, sourceEventId));
    }

    /** Deterministic so rebuilds reproduce identical rows. */
    static UUID adjustmentId(UUID sourceEventId) {
        return UUID.nameUUIDFromBytes(("adj:" + sourceEventId).getBytes(StandardCharsets.UTF_8));
    }
}
