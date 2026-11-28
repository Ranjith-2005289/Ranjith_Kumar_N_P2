package com.aptos.ledger.application.service;

import com.aptos.ledger.application.port.GiftCardRedemptionRepository.Outcome;
import java.util.UUID;

/**
 * The immediate answer for one GIFT_CARD_REDEEM event of a batch (for a replayed event: its original outcome).
 * {@code balanceMinor} is the card's balance when the batch's transaction committed.
 */
public record RedemptionResult(UUID eventId, String cardId, Outcome outcome, String reason, String flag,
                               long shortfallMinor, long balanceMinor) {}
