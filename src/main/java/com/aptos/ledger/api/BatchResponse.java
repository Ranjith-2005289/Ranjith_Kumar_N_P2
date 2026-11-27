package com.aptos.ledger.api;

import java.util.UUID;

public record BatchResponse(UUID batchId, int acceptedCount, int duplicateCount, int parkedCount, String instanceId) {}
