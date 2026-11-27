package com.aptos.ledger.api;

import com.aptos.ledger.application.service.LedgerQueryService;
import com.aptos.ledger.application.service.LedgerQueryService.ExceptionsView;
import com.aptos.ledger.application.service.LedgerQueryService.GiftCardView;
import com.aptos.ledger.application.service.LedgerQueryService.LoyaltyView;
import com.aptos.ledger.application.service.LedgerQueryService.StoreDayView;
import com.aptos.ledger.application.service.LedgerQueryService.StoreTotalsView;
import com.aptos.ledger.application.service.LedgerQueryService.TransactionView;
import java.time.LocalDate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Read side: snapshot-consistent queries only. */
@RestController
@RequestMapping("/api/v1")
public class LedgerQueryController {

    private final LedgerQueryService queries;

    public LedgerQueryController(LedgerQueryService queries) {
        this.queries = queries;
    }

    @GetMapping("/stores/{storeId}/days/{businessDay}")
    public StoreDayView storeDay(@PathVariable String storeId, @PathVariable LocalDate businessDay) {
        return queries.storeDay(storeId, businessDay);
    }

    @GetMapping("/stores/{storeId}/totals")
    public StoreTotalsView storeTotals(@PathVariable String storeId) {
        return queries.storeTotals(storeId);
    }

    @GetMapping("/transactions/{txnId}")
    public TransactionView transaction(@PathVariable String txnId) {
        return queries.transaction(txnId);
    }

    @GetMapping("/gift-cards/{cardId}")
    public GiftCardView giftCard(@PathVariable String cardId) {
        return queries.giftCard(cardId);
    }

    @GetMapping("/loyalty/{customerId}")
    public LoyaltyView loyalty(@PathVariable String customerId) {
        return queries.loyalty(customerId);
    }

    @GetMapping("/exceptions")
    public ExceptionsView exceptions() {
        return queries.exceptions();
    }
}
