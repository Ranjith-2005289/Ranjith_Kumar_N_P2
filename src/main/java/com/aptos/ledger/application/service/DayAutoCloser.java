package com.aptos.ledger.application.service;

import com.aptos.ledger.application.port.StoreDayRepository;
import com.aptos.ledger.application.port.StoreDayRepository.StoreDayRow;
import com.aptos.ledger.domain.BusinessDayResolver;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The 02:00 close, without anyone calling an API. Every tick it closes every OPEN store-day older than the current
 * business day through the same idempotent {@link DayCloseService} (so a replica restart, two replicas ticking at
 * once, or a manual close are all harmless) and emits one structured {@code DAY_CLOSE_REPORT} line per day.
 */
@Component
public class DayAutoCloser {

    static final String REPORT_PREFIX = "DAY_CLOSE_REPORT";
    private static final int PAGE_SIZE = 500;
    private static final int MAX_ROUNDS = 400;                  // > 1 year of backlog per call; the rest next tick
    private static final Logger log = LoggerFactory.getLogger(DayAutoCloser.class);

    private final StoreDayRepository storeDays;
    private final DayCloseService dayClose;
    private final BusinessDayResolver resolver;
    private final boolean enabled;

    public DayAutoCloser(StoreDayRepository storeDays, DayCloseService dayClose, BusinessDayResolver resolver,
                         @Value("${ledger.auto-close.enabled:true}") boolean enabled) {
        this.storeDays = storeDays;
        this.dayClose = dayClose;
        this.resolver = resolver;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${ledger.auto-close.interval-ms:30000}",
            initialDelayString = "${ledger.auto-close.interval-ms:30000}")
    void tick() {
        if (enabled) {
            closeDueDays(Instant.now());
        }
    }

    /**
     * Closes every OPEN day older than the current business day, draining the whole backlog in this call: closing a
     * day opens the next one, so a store that was idle for N days is walked forward N days right now instead of one
     * day per tick (which would trickle DAY_CLOSE events into the log for hours). A failure on one day is logged and
     * that day is skipped until the next tick.
     *
     * @return number of store-days closed by this call
     */
    public int closeDueDays(Instant now) {
        LocalDate currentBusinessDay = resolver.resolve(now);
        Set<String> failed = new HashSet<>();
        int closed = 0;
        for (int round = 0; round < MAX_ROUNDS; round++) {
            int closedThisRound = 0;
            int attempted = 0;
            for (StoreDayRow due : storeDays.findOpenBefore(currentBusinessDay, PAGE_SIZE)) {
                if (!failed.add(due.storeId() + "|" + due.businessDay())) {
                    continue;                                   // already failed in this call: retry on the next tick
                }
                attempted++;
                try {
                    StoreDayRow row = dayClose.close(due.storeId(), due.businessDay());
                    failed.remove(due.storeId() + "|" + due.businessDay());
                    log.info("{} storeId={} businessDay={} totalMinor={} closeHash={}", REPORT_PREFIX, row.storeId(),
                            row.businessDay(), row.totalMinor(), row.closeHash());
                    closedThisRound++;
                } catch (RuntimeException e) {
                    log.warn("Auto-close of store {} day {} failed, will retry next tick: {}", due.storeId(),
                            due.businessDay(), e.toString());
                }
            }
            closed += closedThisRound;
            if (attempted == 0) {
                break;                                          // nothing (new) is due
            }
        }
        return closed;
    }
}
