package com.aptos.ledger.application.service;

import java.util.List;
import java.util.UUID;

/**
 * {@code parked}: newly applied VOID/RETURN events that arrived before their sale and were parked.
 * {@code redemptionOutcomes}: one entry per distinct GIFT_CARD_REDEEM event in the batch, in batch order.
 */
public record BatchResult(UUID batchId, int received, int applied, int duplicates, int parked,
                          List<RedemptionResult> redemptionOutcomes) {}
