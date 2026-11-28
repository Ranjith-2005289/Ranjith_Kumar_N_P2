package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.DayAdjustmentRepository;
import com.aptos.ledger.application.port.StoreDayRepository;
import com.aptos.ledger.application.port.StoreDayRepository.StoreDayRow;
import com.aptos.ledger.application.port.TransactionRepository;
import com.aptos.ledger.application.service.Hashing;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent.DayCloseEvent;
import com.aptos.ledger.domain.StoreDayStatus;
import java.time.LocalDate;
import org.springframework.stereotype.Component;

/** Closes a business day: canonical SHA-256 over its total, transactions and adjustments; opens the next day. */
@Component
public class DayCloseHandler implements EventHandler<DayCloseEvent> {

    private final StoreDayRepository storeDays;
    private final TransactionRepository transactions;
    private final DayAdjustmentRepository adjustments;

    public DayCloseHandler(StoreDayRepository storeDays, TransactionRepository transactions,
                           DayAdjustmentRepository adjustments) {
        this.storeDays = storeDays;
        this.transactions = transactions;
        this.adjustments = adjustments;
    }

    @Override
    public Class<DayCloseEvent> supportedType() {
        return DayCloseEvent.class;
    }

    @Override
    public void handle(EventEnvelope<DayCloseEvent> env) {
        String store = env.storeId();
        LocalDate day = env.payload().businessDay();
        storeDays.ensureOpen(store, day);
        StoreDayRow row = storeDays.findForUpdate(store, day).orElseThrow();
        if (!row.status().canTransitionTo(StoreDayStatus.CLOSED)) {
            return;                       // already CLOSED: closing twice is a no-op
        }
        StringBuilder canonical = new StringBuilder()
                .append("DAY|").append(store).append('|').append(day).append('|').append(row.totalMinor()).append('\n');
        transactions.findByStoreAndDay(store, day).forEach(t -> canonical.append("TX|").append(t.txnId()).append('|')
                .append(t.amountMinor()).append('|').append(t.status()).append('\n'));
        adjustments.findByAppliedDay(store, day).forEach(a -> canonical.append("ADJ|").append(a.sourceEventId()).append('|')
                .append(a.originDay()).append('|').append(a.deltaMinor()).append('\n'));

        storeDays.close(store, day, env.occurredAt(), Hashing.sha256Hex(canonical.toString()));
        storeDays.ensureOpen(store, day.plusDays(1));
    }
}
