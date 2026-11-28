package com.aptos.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.aptos.ledger.application.handler.EventHandlerRegistry;
import com.aptos.ledger.application.port.EventStoreRepository;
import com.aptos.ledger.application.port.EventStoreRepository.EventPage;
import com.aptos.ledger.application.port.LedgerLockRepository;
import com.aptos.ledger.application.port.ProjectionStateRepository;
import com.aptos.ledger.application.port.SnapshotRepository;
import com.aptos.ledger.application.service.BatchIngestionService;
import com.aptos.ledger.application.service.RebuildResult;
import com.aptos.ledger.application.service.RebuildService;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import com.aptos.ledger.domain.PosEvent.GiftCardLoadEvent;
import com.aptos.ledger.domain.PosEvent.LoyaltyEarnEvent;
import com.aptos.ledger.domain.PosEvent.SaleEvent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Rebuild reads the log in keyset pages (WHERE global_pos > cursor ORDER BY global_pos LIMIT n), not all at once. */
class KeysetRebuildTest extends AbstractPostgresTest {

    @Autowired BatchIngestionService ingestion;
    @Autowired EventStoreRepository eventStore;
    @Autowired EventHandlerRegistry registry;
    @Autowired ProjectionStateRepository projections;
    @Autowired SnapshotRepository snapshots;
    @Autowired LedgerLockRepository ledgerLock;
    @Autowired RebuildService defaultRebuild;
    @Autowired PlatformTransactionManager txManager;
    @Autowired JdbcTemplate jdbc;

    private final List<UUID> ids = new ArrayList<>();

    @BeforeEach
    void seed() {
        resetDatabase(jdbc);
        ids.clear();
        long seq = 0;
        for (int i = 0; i < 12; i++) {                         // 12 events of three different types, one batch each
            PosEvent payload = switch (i % 3) {
                case 0 -> new SaleEvent("T-" + i, 100 + i);
                case 1 -> new GiftCardLoadEvent("C-" + i, 500);
                default -> new LoyaltyEarnEvent("U-" + i, 10);
            };
            UUID id = UUID.randomUUID();
            ids.add(id);
            ingestion.ingest(List.of(new EventEnvelope<>(id, UUID.randomUUID(), "store-1", "T1", ++seq,
                    Instant.parse("2026-03-09T10:00:00Z").plusSeconds(i), payload)));
        }
    }

    private RebuildResult rebuildWithPageSize(int pageSize) {
        RebuildService service = new RebuildService(eventStore, registry, projections, snapshots, ledgerLock, pageSize);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        return tx.execute(status -> service.rebuild(false));
    }

    @Test
    void pagesAreDisjointAscendingAndCoverTheWholeLogInOrder() {
        List<UUID> seen = new ArrayList<>();
        long cursor = 0;
        List<Integer> sizes = new ArrayList<>();
        while (true) {
            EventPage page = eventStore.fetchPage(cursor, 5);
            if (page.events().isEmpty()) {
                assertThat(page.lastGlobalPos()).isEqualTo(cursor);          // empty page leaves the cursor alone
                break;
            }
            sizes.add(page.events().size());
            assertThat(page.lastGlobalPos()).isGreaterThan(cursor);
            page.events().forEach(e -> seen.add(e.eventId()));
            cursor = page.lastGlobalPos();
        }
        assertThat(sizes).containsExactly(5, 5, 2);
        assertThat(seen).containsExactlyElementsOf(ids);
    }

    @Test
    void fetchPageNeverReturnsMoreThanTheLimit() {
        assertThat(eventStore.fetchPage(0, 1).events()).hasSize(1);
        assertThat(eventStore.fetchPage(0, 1000).events()).hasSize(12);
    }

    @Test
    void rebuildGivesTheSameHashForEveryPageSize() {
        for (int pageSize : new int[] {1, 3, 5, 6, 12, 13, 5000}) {                // incl. exact multiples and one page
            RebuildResult r = rebuildWithPageSize(pageSize);
            assertThat(r.matched()).as("page size %d", pageSize).isTrue();
            assertThat(r.eventsReplayed()).as("page size %d", pageSize).isEqualTo(12);
            assertThat(r.afterHash()).isEqualTo(r.beforeHash());
        }
    }

    @Test
    void rebuildFromASnapshotReplaysOnlyTheTailInPages() {
        defaultRebuild.createSnapshot();
        for (int i = 0; i < 4; i++) {
            ingestion.ingest(List.of(new EventEnvelope<>(UUID.randomUUID(), UUID.randomUUID(), "store-1", "T1", 100 + i,
                    Instant.parse("2026-03-09T12:00:00Z").plusSeconds(i), new SaleEvent("TAIL-" + i, 100))));
        }
        RebuildService small = new RebuildService(eventStore, registry, projections, snapshots, ledgerLock, 3);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
        RebuildResult r = tx.execute(status -> small.rebuild(true));

        assertThat(r.matched()).isTrue();
        assertThat(r.eventsReplayed()).isEqualTo(4);
    }

    @Test
    void pageSizeMustBePositive() {
        assertThatThrownBy(() -> new RebuildService(eventStore, registry, projections, snapshots, ledgerLock, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
