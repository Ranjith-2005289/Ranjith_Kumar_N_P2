package com.aptos.ledger.application.port;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface SnapshotRepository {

    record Snapshot(UUID snapshotId, long asOfGlobalPos, String stateHash, String stateJson, Instant createdAt) {}

    void save(Snapshot snapshot);

    Optional<Snapshot> findLatest();
}
