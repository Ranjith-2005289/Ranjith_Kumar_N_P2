package com.aptos.ledger.application.port;

import com.aptos.ledger.domain.TransactionStatus;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TransactionRepository {

    record TxnRow(String txnId, String storeId, LocalDate businessDay, long amountMinor,
                  TransactionStatus status, UUID sourceEventId) {}

    void insert(TxnRow row);

    Optional<TxnRow> findById(String txnId);

    void updateStatus(String txnId, TransactionStatus status);

    List<TxnRow> findByStoreAndDay(String storeId, LocalDate businessDay);
}
