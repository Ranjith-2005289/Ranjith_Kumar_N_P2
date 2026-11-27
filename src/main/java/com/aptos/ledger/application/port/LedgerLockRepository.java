package com.aptos.ledger.application.port;

/**
 * Ingestion holds the shared lock; snapshots and rebuilds hold the exclusive lock. This guarantees a snapshot's
 * {@code as_of_global_pos} never has an uncommitted lower-position event behind it.
 */
public interface LedgerLockRepository {
    void lockShared();
    void lockExclusive();
}
