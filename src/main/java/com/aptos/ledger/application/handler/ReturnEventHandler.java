package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.ParkedReturnRepository;
import com.aptos.ledger.application.port.ParkedReturnRepository.Kind;
import com.aptos.ledger.application.port.ParkedReturnRepository.ParkedRow;
import com.aptos.ledger.application.port.TransactionRepository;
import com.aptos.ledger.application.port.TransactionRepository.TxnRow;
import com.aptos.ledger.application.service.DayClosePostingService;
import com.aptos.ledger.domain.BusinessDayResolver;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent.ReturnEvent;
import com.aptos.ledger.domain.TransactionStatus;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class ReturnEventHandler implements EventHandler<ReturnEvent> {

    private final TransactionRepository transactions;
    private final ParkedReturnRepository parked;
    private final DayClosePostingService posting;
    private final BusinessDayResolver resolver;

    public ReturnEventHandler(TransactionRepository transactions, ParkedReturnRepository parked,
                              DayClosePostingService posting, BusinessDayResolver resolver) {
        this.transactions = transactions;
        this.parked = parked;
        this.posting = posting;
        this.resolver = resolver;
    }

    @Override
    public Class<ReturnEvent> supportedType() {
        return ReturnEvent.class;
    }

    @Override
    public void handle(EventEnvelope<ReturnEvent> env) {
        ReturnEvent ret = env.payload();
        Optional<TxnRow> txn = transactions.findById(ret.refTxnId());
        if (txn.isEmpty()) {
            parked.park(new ParkedRow(env.eventId(), ret.refTxnId(), env.storeId(), Kind.RETURN,
                    ret.amountMinor(), env.occurredAt()));
            return;
        }
        TxnRow t = txn.get();
        if (t.status() != TransactionStatus.COMPLETED) {
            return; // VOIDED or already RETURNED: a second refund must not be paid twice
        }
        transactions.updateStatus(t.txnId(), t.status().transitionTo(TransactionStatus.RETURNED));
        posting.post(env.storeId(), resolver.resolve(env.occurredAt()), -ret.amountMinor(), env.eventId(), "RETURN");
    }
}
