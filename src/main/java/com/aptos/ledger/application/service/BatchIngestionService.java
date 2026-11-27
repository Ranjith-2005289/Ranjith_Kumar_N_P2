package com.aptos.ledger.application.service;

import com.aptos.ledger.domain.EventEnvelope;
import com.aptos.ledger.domain.PosEvent;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;

/** Entry point for batches: retries the whole atomic transaction on 40001 / 40P01. */
@Service
public class BatchIngestionService {

    private static final Logger log = LoggerFactory.getLogger(BatchIngestionService.class);
    private static final int MAX_ATTEMPTS = 20;
    private static final Set<String> RETRYABLE_SQL_STATES = Set.of("40001", "40P01");

    private final BatchTransactionalProcessor processor;

    public BatchIngestionService(BatchTransactionalProcessor processor) {
        this.processor = processor;
    }

    public BatchResult ingest(List<? extends EventEnvelope<? extends PosEvent>> batch) {
        if (batch == null || batch.isEmpty()) {
            throw new IllegalArgumentException("batch must not be empty");
        }
        for (int attempt = 1; ; attempt++) {
            try {
                return processor.process(batch);
            } catch (RuntimeException e) {
                if (!isRetryable(e) || attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                log.debug("Retrying batch (attempt {}) after {}", attempt, e.getClass().getSimpleName());
                backoff(attempt);
            }
        }
    }

    public static boolean isRetryable(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof ConcurrencyFailureException) {
                return true;
            }
            if (c instanceof SQLException sql && sql.getSQLState() != null
                    && RETRYABLE_SQL_STATES.contains(sql.getSQLState())) {
                return true;
            }
            if (c.getCause() == c) {
                break;
            }
        }
        return false;
    }

    private static void backoff(int attempt) {
        try {
            // exponential, fully jittered: ~20ms, 40ms, ... capped at 500ms, so contending batches spread out
            long bound = Math.min(500L, 10L << Math.min(attempt, 6));
            Thread.sleep(ThreadLocalRandom.current().nextLong(1L, bound + 1));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while retrying batch", ie);
        }
    }
}
