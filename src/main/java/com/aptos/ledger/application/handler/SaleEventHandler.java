package com.aptos.ledger.application.handler;

import com.aptos.ledger.application.port.ParkedReturnRepository;
import com.aptos.ledger.application.port.ParkedReturnRepository.Kind;
import com.aptos.ledger.application.port.ParkedReturnRepository.ParkedRow;
import com.aptos.ledger.application.port.TransactionRepository;
import com.aptos.ledger.application.port.TransactionRepository.TxnRow;
import com.aptos.ledger.application.service.DayClosePostingService;
import com.aptos.ledger.domain.BusinessDayResolver;
import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent.SaleEvent;
import com.aptos.ledger.domain.TransactionStatus;
import java.time.LocalDate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class SaleEventHandler implements EventHandler<SaleEvent> {

    private static final Logger log = LoggerFactory.getLogger(SaleEventHandler.class);

    private final TransactionRepository transactions;
    private final ParkedReturnRepository parked;
    private final DayClosePostingService posting;
    private final BusinessDayResolver resolver;

    public SaleEventHandler(TransactionRepository transactions, ParkedReturnRepository parked,
                            DayClosePostingService posting, BusinessDayResolver resolver) {
        this.transactions = transactions;
        this.parked = parked;
        this.posting = posting;
        this.resolver = resolver;
    }

    @Override
    public Class<SaleEvent> supportedType() {
        return SaleEvent.class;
    }

    @Override
    public void handle(EventEnvelope<SaleEvent> env) {
        SaleEvent sale = env.payload();
        if (transactions.findById(sale.txnId()).isPresent()) {
            log.warn("Sale {} already recorded; ignoring second sale event {}", sale.txnId(), env.eventId());
            return;
        }
        LocalDate day = resolver.resolve(env.occurredAt());
        List<ParkedRow> waiting = parked.findUnresolvedByRefTxn(sale.txnId());
        boolean voided = waiting.stream().anyMatch(p -> p.kind() == Kind.VOID);

        if (voided) {
            // Void beat the sale: net zero revenue, nothing is ever posted.
            transactions.insert(new TxnRow(sale.txnId(), env.storeId(), day, sale.amountMinor(),
                    TransactionStatus.VOIDED, env.eventId()));
            waiting.forEach(p -> parked.markResolved(p.eventId()));
            return;
        }

        transactions.insert(new TxnRow(sale.txnId(), env.storeId(), day, sale.amountMinor(),
                TransactionStatus.COMPLETED, env.eventId()));
        posting.post(env.storeId(), day, sale.amountMinor(), env.eventId(), "SALE");

        boolean returned = false;
        for (ParkedRow p : waiting) {
            if (!returned) {
                transactions.updateStatus(sale.txnId(), TransactionStatus.COMPLETED.transitionTo(TransactionStatus.RETURNED));
                posting.post(p.storeId(), resolver.resolve(p.occurredAt()), -p.amountMinor(), p.eventId(), "RETURN");
                returned = true;
            }
            parked.markResolved(p.eventId());
        }
    }
}
