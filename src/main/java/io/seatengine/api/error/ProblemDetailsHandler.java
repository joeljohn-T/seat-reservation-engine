package io.seatengine.api.error;

import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.ReservationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Turns every error into an RFC 7807 Problem Details body ({@code application/problem+json})
 * with a stable {@code code} property that clients can branch on.
 *
 * <p>Extending {@link ResponseEntityExceptionHandler} means Spring's own errors (malformed JSON,
 * unknown path, wrong method) also come out as Problem Details; {@link #handleExceptionInternal}
 * adds the {@code code} to those.
 */
@RestControllerAdvice
public class ProblemDetailsHandler extends ResponseEntityExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(ProblemDetailsHandler.class);
	private static final String CODE = "code";

	@ExceptionHandler(ReservationException.class)
	public ResponseEntity<ProblemDetail> handleReservation(ReservationException ex) {
		ErrorCode code = ex.code();
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(code.httpStatus()), ex.getMessage());
		problem.setProperty(CODE, code.name());
		ex.properties().forEach(problem::setProperty);
		ResponseEntity.BodyBuilder response = ResponseEntity.status(code.httpStatus());
		if (ex.retryAfter() != null) {
			response.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds(ex.retryAfter())));
		}
		return response.body(problem);
	}

	/** Retry-After takes whole seconds; round up, so the client never retries too early, and never send 0. */
	static long retryAfterSeconds(Duration wait) {
		long millis = Math.max(wait.toMillis(), 1);
		return (millis + 999) / 1000;
	}

	/**
	 * Postgres gave up waiting for a row lock (deadlock victim or lock timeout). The transaction
	 * was rolled back, so nothing changed and the client can safely retry.
	 */
	@ExceptionHandler(PessimisticLockingFailureException.class)
	public ResponseEntity<ProblemDetail> handleLockFailure(PessimisticLockingFailureException ex) {
		log.warn("Lock contention: {}", ex.getMostSpecificCause().getMessage());
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
				"too much contention on these seats, please retry");
		problem.setProperty(CODE, ErrorCode.CONTENTION.name());
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1").body(problem);
	}

	/**
	 * No pooled database connection became free within Hikari's {@code connection-timeout}.
	 * With virtual threads the number of concurrent requests is no longer capped by a thread
	 * pool, so the connection pool is where overload shows up: requests queue for a connection,
	 * and after the timeout they get this 503 instead of waiting forever. Nothing was written,
	 * so a retry is safe. (JdbcTemplate reports it as CannotGetJdbcConnectionException; a
	 * transaction that can't get its connection reports CannotCreateTransactionException.)
	 */
	@ExceptionHandler({CannotGetJdbcConnectionException.class, CannotCreateTransactionException.class})
	public ResponseEntity<ProblemDetail> handleNoConnection(Exception ex) {
		log.warn("No database connection available: {}", ex.getMessage());
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
				"the service is overloaded (no database connection became available in time), please retry");
		problem.setProperty(CODE, ErrorCode.CONTENTION.name());
		return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "1").body(problem);
	}

	@ExceptionHandler(Exception.class)
	public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex) {
		log.error("Unhandled exception", ex);
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "unexpected server error");
		problem.setProperty(CODE, ErrorCode.INTERNAL_ERROR.name());
		return ResponseEntity.internalServerError().body(problem);
	}

	@Override
	protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
			HttpStatusCode statusCode, WebRequest request) {
		ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
		if (response != null && response.getBody() instanceof ProblemDetail problem) {
			problem.setProperty(CODE, codeFor(ex, statusCode));
			if (ex instanceof MethodArgumentNotValidException invalid) {
				problem.setDetail("request body failed validation");
				problem.setProperty("errors", fieldErrors(invalid.getFieldErrors()));
			}
		}
		return response;
	}

	private static String codeFor(Exception ex, HttpStatusCode status) {
		if (ex instanceof MethodArgumentNotValidException || ex instanceof HandlerMethodValidationException) {
			return ErrorCode.VALIDATION_FAILED.name();
		}
		if (ex instanceof HttpMessageNotReadableException) {
			return ErrorCode.MALFORMED_REQUEST.name();
		}
		if (ex instanceof MissingRequestHeaderException) {
			return ErrorCode.MISSING_HEADER.name();
		}
		// Framework errors without a domain code (404 for an unknown path, 405, 415...) use the
		// HTTP status name, e.g. NOT_FOUND, which is just as stable.
		HttpStatus resolved = HttpStatus.resolve(status.value());
		return resolved != null ? resolved.name() : String.valueOf(status.value());
	}

	private static List<Map<String, String>> fieldErrors(List<FieldError> errors) {
		return errors.stream()
				.map(e -> Map.of("field", e.getField(), "message", String.valueOf(e.getDefaultMessage())))
				.toList();
	}
}
