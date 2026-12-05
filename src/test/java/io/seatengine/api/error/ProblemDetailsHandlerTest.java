package io.seatengine.api.error;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class ProblemDetailsHandlerTest {

	@Test
	void retryAfterRoundsUpToWholeSecondsAndIsNeverZero() {
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ZERO)).isEqualTo(1);
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofMillis(1))).isEqualTo(1);
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofMillis(1000))).isEqualTo(1);
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofMillis(1001))).isEqualTo(2);
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofSeconds(5))).isEqualTo(5);
	}

	@Test
	void noFreeDatabaseConnectionIsA503ContentionWithRetryAfter() {
		ProblemDetailsHandler handler = new ProblemDetailsHandler();

		for (Exception noConnection : new Exception[] {
				new CannotGetJdbcConnectionException("Connection is not available, request timed out after 3000ms"),
				new CannotCreateTransactionException("Could not open JDBC Connection for transaction")}) {
			ResponseEntity<ProblemDetail> response = handler.handleNoConnection(noConnection);

			assertThat(response.getStatusCode().value()).isEqualTo(503);
			assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
			assertThat(response.getBody().getProperties()).containsEntry("code", "CONTENTION");
		}
	}
}
