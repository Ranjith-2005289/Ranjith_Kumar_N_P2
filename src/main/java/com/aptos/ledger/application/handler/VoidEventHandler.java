package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.ParkedReturnRepository;
import com.aptos.ledger.application.port.ParkedReturnRepository.Kind;
import com.aptos.ledger.application.port.ParkedReturnRepository.ParkedRow;
import com.aptos.ledger.application.port.TransactionRepository;
import com.aptos.ledger.application.port.TransactionRepository.TxnRow;
import com.aptos.ledger.application.service.DayClosePostingService;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent.VoidEvent;
import com.aptos.ledger.domain.TransactionStatus;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class VoidEventHandler implements EventHandler<VoidEvent> {

    private final TransactionRepository transactions;
    private final ParkedReturnRepository parked;
    private final DayClosePostingService posting;

    public VoidEventHandler(TransactionRepository transactions, ParkedReturnRepository parked,
                            DayClosePostingService posting) {
        this.transactions = transactions;
        this.parked = parked;
        this.posting = posting;
    }

    @Override
    public Class<VoidEvent> supportedType() {
        return VoidEvent.class;
    }

    @Override
    public void handle(EventEnvelope<VoidEvent> env) {
        String ref = env.payload().refTxnId();
        Optional<TxnRow> txn = transactions.findById(ref);
        if (txn.isEmpty()) {
            parked.park(new ParkedRow(env.eventId(), ref, env.storeId(), Kind.VOID, 0, env.occurredAt()));
            return;
        }
        TxnRow t = txn.get();
        if (t.status() != TransactionStatus.COMPLETED) {
            return; // already VOIDED (idempotent) or RETURNED (terminal): nothing to do
        }
        transactions.updateStatus(ref, t.status().transitionTo(TransactionStatus.VOIDED));
        // Reverse against the ORIGINAL sale's business day; if that day is closed this becomes a forward adjustment.
        posting.post(t.storeId(), t.businessDay(), -t.amountMinor(), env.eventId(), "VOID");
    }
}
