package com.aptos.ledger.application.service;

import java.util.UUID;

public record BatchResult(UUID batchId, int received, int applied, int duplicates) {}
