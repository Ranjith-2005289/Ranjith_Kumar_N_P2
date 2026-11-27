package com.aptos.ledger.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.aptos.ledger.domain.IllegalStateTransitionException;
import com.aptos.ledger.domain.InsufficientFundsException;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.UncategorizedSQLException;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void domainConflictsMapTo409() {
        var r1 = handler.conflict(new InsufficientFundsException("GC-1", 100, 200));
        var r2 = handler.conflict(new IllegalStateTransitionException("StoreDay CLOSED -> OPEN"));
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r2.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r1.getBody().getTitle()).isEqualTo("Conflict");
    }

    @Test
    void exhaustedSerializationRetriesMapTo503WithRetryAfter() {
        var viaSql = handler.unexpected(new UncategorizedSQLException("x", "sql", new SQLException("ser", "40001")));
        var viaSpring = handler.unexpected(new CannotAcquireLockException("deadlock"));
        for (var r : new Object[] {viaSql, viaSpring}) {
            @SuppressWarnings("unchecked")
            var resp = (org.springframework.http.ResponseEntity<org.springframework.http.ProblemDetail>) r;
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(resp.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        }
    }

    @Test
    void unknownErrorsMapTo500WithoutLeakingDetails() {
        var r = handler.unexpected(new IllegalStateException("secret internals"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(r.getBody().getDetail()).doesNotContain("secret");
    }
}
