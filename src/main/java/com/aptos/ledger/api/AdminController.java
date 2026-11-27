package com.aptos.ledger.api;

import com.aptos.ledger.application.port.SnapshotRepository.Snapshot;
import com.aptos.ledger.application.port.StoreDayRepository.StoreDayRow;
import com.aptos.ledger.application.service.DayCloseService;
import com.aptos.ledger.application.service.RebuildResult;
import com.aptos.ledger.application.service.RebuildService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Operator actions: day close, snapshots, rebuilds. */
@RestController
@RequestMapping("/api/v1")
public class AdminController {

    public record SnapshotResponse(UUID snapshotId, long asOfGlobalPos, String stateHash, Instant createdAt) {}

    private final DayCloseService dayClose;
    private final RebuildService rebuild;

    public AdminController(DayCloseService dayClose, RebuildService rebuild) {
        this.dayClose = dayClose;
        this.rebuild = rebuild;
    }

    @PostMapping("/stores/{storeId}/days/{businessDay}/close")
    public StoreDayRow closeDay(@PathVariable String storeId, @PathVariable LocalDate businessDay) {
        return dayClose.close(storeId, businessDay);
    }

    @PostMapping("/admin/snapshots")
    public SnapshotResponse createSnapshot() {
        Snapshot s = rebuild.createSnapshot();
        return new SnapshotResponse(s.snapshotId(), s.asOfGlobalPos(), s.stateHash(), s.createdAt());
    }

    @PostMapping("/admin/rebuild")
    public RebuildResult rebuild(@RequestParam(defaultValue = "false") boolean useSnapshot) {
        return rebuild.rebuild(useSnapshot);
    }
}
