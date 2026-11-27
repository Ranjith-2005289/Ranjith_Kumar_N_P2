package com.aptos.ledger.api;

import com.aptos.ledger.domain.PosEvent;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record IngestBatchRequest(
        @NotNull UUID batchId,
        @NotEmpty @Size(max = 1000) List<@NotNull @Valid EventDto> events) {

    public record EventDto(
            @NotNull UUID eventId,
            @NotBlank @Size(max = 64) String storeId,
            @NotBlank @Size(max = 64) String terminalId,
            @NotNull @PositiveOrZero Long seq,
            @NotNull Instant occurredAt,
            @NotNull PosEvent payload) {}
}
