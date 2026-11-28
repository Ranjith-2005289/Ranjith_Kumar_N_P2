package com.aptos.ledger.application.service;

import com.aptos.ledger.application.handler.EventHandlerRegistry;
import com.aptos.ledger.application.port.EventStoreRepository;
import com.aptos.ledger.application.port.EventStoreRepository.EventPage;
import com.aptos.ledger.application.port.LedgerLockRepository;
import com.aptos.ledger.application.port.ProjectionStateRepository;
import com.aptos.ledger.application.port.SnapshotRepository;
import com.aptos.ledger.application.port.SnapshotRepository.Snapshot;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Level 2: canonical SHA-256 over the projection state. Level 3: point-in-time snapshots and full or
 * snapshot+tail rebuilds that replay the event log through the exact same handler registry.
 * Both take the exclusive ledger lock, so ingestion pauses and no lower-position event can commit behind a snapshot.
 */
@Service
public class RebuildService {

    private final EventStoreRepository eventStore;
    private final EventHandlerRegistry registry;
    private final ProjectionStateRepository projections;
    private final SnapshotRepository snapshots;
    private final LedgerLockRepository ledgerLock;
    private final int pageSize;

    public RebuildService(EventStoreRepository eventStore, EventHandlerRegistry registry,
                          ProjectionStateRepository projections, SnapshotRepository snapshots,
                          LedgerLockRepository ledgerLock,
                          @Value("${ledger.rebuild.page-size:5000}") int pageSize) {
        if (pageSize < 1) {
            throw new IllegalArgumentException("ledger.rebuild.page-size must be >= 1");
        }
        this.pageSize = pageSize;
        this.eventStore = eventStore;
        this.registry = registry;
        this.projections = projections;
        this.snapshots = snapshots;
        this.ledgerLock = ledgerLock;
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public Snapshot createSnapshot() {
        ledgerLock.lockExclusive();
        Snapshot snapshot = new Snapshot(UUID.randomUUID(), eventStore.maxGlobalPos(), computeHash(),
                projections.exportStateJson(), Instant.now());
        snapshots.save(snapshot);
        return snapshot;
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    public RebuildResult rebuild(boolean useSnapshot) {
        ledgerLock.lockExclusive();
        String before = computeHash();

        projections.truncateAll();
        long after = 0;
        if (useSnapshot) {
            Optional<Snapshot> latest = snapshots.findLatest();
            if (latest.isPresent()) {
                projections.restoreState(latest.get().stateJson());
                after = latest.get().asOfGlobalPos();
            }
        }
        // Keyset-paged replay: only one page of events is ever in memory, however long the log is.
        long replayed = 0;
        long cursor = after;
        EventPage page;
        do {
            page = eventStore.fetchPage(cursor, pageSize);
            for (EventEnvelope<? extends PosEvent> env : page.events()) {
                registry.dispatch(env);
            }
            replayed += page.events().size();
            cursor = page.lastGlobalPos();
        } while (page.events().size() == pageSize);
        String afterHash = computeHash();
        return new RebuildResult(before, afterHash, before.equals(afterHash), replayed);
    }

    private String computeHash() {
        return Hashing.sha256Hex(String.join("\n", projections.canonicalLines()));
    }
}
