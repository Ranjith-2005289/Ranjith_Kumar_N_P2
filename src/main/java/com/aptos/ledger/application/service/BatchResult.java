package com.aptos.ledger.application.service;

import java.util.UUID;

/** {@code parked}: newly applied VOID/RETURN events that arrived before their sale and were parked. */
public record BatchResult(UUID batchId, int received, int applied, int duplicates, int parked) {}
