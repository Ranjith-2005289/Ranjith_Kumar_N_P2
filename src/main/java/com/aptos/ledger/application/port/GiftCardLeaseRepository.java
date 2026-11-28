package com.aptos.ledger.application.port;

import com.aptos.ledger.domain.GiftCardLease;
import java.util.List;
import java.util.Optional;

/** Per-store offline leases. Every call happens while the card row is locked {@code FOR UPDATE}. */
public interface GiftCardLeaseRepository {

    Optional<GiftCardLease> find(String cardId, String storeId);

    void save(GiftCardLease lease);

    /** Sum of {@code granted - used} over all stores: funds already promised to offline terminals. */
    long sumUnusedMinor(String cardId);

    List<GiftCardLease> findByCard(String cardId);
}
