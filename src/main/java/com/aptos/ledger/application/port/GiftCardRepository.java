package com.aptos.ledger.application.port;

import com.aptos.ledger.domain.GiftCard;
import java.util.Collection;
import java.util.Optional;

public interface GiftCardRepository {

    /** Creates a zero-balance card if absent (race-safe). */
    void ensureExists(String cardId);

    /** {@code SELECT ... FOR UPDATE}. */
    Optional<GiftCard> findByIdForUpdate(String cardId);

    Optional<GiftCard> findById(String cardId);

    /** Locks rows in the given (already sorted) order, so concurrent batches cannot deadlock on cards. */
    void lockAllForUpdate(Collection<String> sortedCardIds);

    void save(GiftCard card);

    java.util.List<GiftCard> findByStatus(com.aptos.ledger.domain.GiftCardStatus status);
}
