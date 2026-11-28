package com.aptos.harness;

import java.util.UUID;

/**
 * One store's balance-lease request for one card, plus the grant the harness' own arithmetic expects
 * ({@code min(requested, balance + limit - already granted)}), so the live API's answer can be cross-checked.
 */
record LeasePlan(String cardId, String storeId, long requestedMinor, long expectedGrantedMinor, UUID requestId) {}
