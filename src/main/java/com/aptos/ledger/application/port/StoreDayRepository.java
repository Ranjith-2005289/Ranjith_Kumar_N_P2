package com.aptos.ledger.application.port;

import com.aptos.ledger.domain.StoreDayStatus;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface StoreDayRepository {

    record StoreDayRow(String storeId, LocalDate businessDay, StoreDayStatus status, long totalMinor, String closeHash) {}

    void ensureOpen(String storeId, LocalDate businessDay);

    Optional<StoreDayRow> find(String storeId, LocalDate businessDay);

    Optional<StoreDayRow> findForUpdate(String storeId, LocalDate businessDay);

    void addToTotal(String storeId, LocalDate businessDay, long deltaMinor);

    /** Earliest OPEN day strictly after {@code day}. */
    Optional<LocalDate> findEarliestOpenAfter(String storeId, LocalDate day);

    Optional<LocalDate> findMaxClosedDay(String storeId);

    boolean existsClosedAfter(String storeId, LocalDate day);

    void close(String storeId, LocalDate businessDay, Instant closedAt, String closeHash);

    List<StoreDayRow> findByStore(String storeId);

    /** OPEN days strictly before {@code day} (oldest first, at most {@code limit}): candidates for the automatic close. */
    List<StoreDayRow> findOpenBefore(LocalDate day, int limit);
}
