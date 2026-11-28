package com.aptos.ledger.api;

import com.aptos.ledger.application.service.GiftCardLeaseService;
import com.aptos.ledger.application.service.GiftCardLeaseService.LeaseView;
import com.aptos.ledger.domain.PosEvent;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A store requests an offline balance lease on a gift card before it goes offline. */
@RestController
@RequestMapping("/api/v1/gift-cards")
public class GiftCardLeaseController {

    /** {@code requestId} (optional) makes a retried request idempotent. */
    public record LeaseRequest(@NotBlank @Size(max = 64) String storeId,
                               @NotNull @Positive @Max(PosEvent.MAX_AMOUNT_MINOR) Long requestedMinor,
                               UUID requestId) {}

    private final GiftCardLeaseService leases;

    public GiftCardLeaseController(GiftCardLeaseService leases) {
        this.leases = leases;
    }

    @PostMapping("/{cardId}/leases")
    public LeaseView requestLease(@PathVariable String cardId, @Valid @RequestBody LeaseRequest request) {
        return leases.requestLease(cardId, request.storeId(), request.requestedMinor(), request.requestId());
    }
}
