package com.aptos.ledger.application.port;

import java.util.List;

/** Bulk operations over all read models (used by snapshots, rebuilds and hash verification). */
public interface ProjectionStateRepository {

    void truncateAll();

    /** JSON document containing every projection table's rows. */
    String exportStateJson();

    void restoreState(String stateJson);

    /** Deterministic text lines (timestamps excluded) describing the full projection state, in canonical order. */
    List<String> canonicalLines();
}
