package com.aptos.ledger.api;

import com.aptos.ledger.application.service.RedemptionResult;
import java.util.List;
import java.util.UUID;

/** {@code redemptionOutcomes} is present only when the batch contains GIFT_CARD_REDEEM events. */
public record BatchResponse(UUID batchId, int acceptedCount, int duplicateCount, int parkedCount, String instanceId,
                            List<RedemptionResult> redemptionOutcomes) {}
