package io.seatengine.domain;

import java.time.Duration;
import java.util.Map;

/**
 * A business-rule failure that maps to a client error. The API layer turns it into a
 * Problem Details response using {@link ErrorCode#httpStatus()} and {@link ErrorCode#name()},
 * plus any extra {@link #properties()} (for example the list of unavailable seats), and a
 * {@code Retry-After} header when {@link #retryAfter()} is set.
 */
public class ReservationException extends RuntimeException {

	private final ErrorCode code;
	private final Map<String, Object> properties;
	private final Duration retryAfter;

	public ReservationException(ErrorCode code, String detail) {
		this(code, detail, Map.of());
	}

	public ReservationException(ErrorCode code, String detail, Map<String, Object> properties) {
		this(code, detail, properties, null);
	}

	/** @param retryAfter how long the client should wait before retrying, or null for no Retry-After header */
	public ReservationException(ErrorCode code, String detail, Map<String, Object> properties, Duration retryAfter) {
		super(detail);
		this.code = code;
		this.properties = Map.copyOf(properties);
		this.retryAfter = retryAfter;
	}

	public ErrorCode code() {
		return code;
	}

	public Map<String, Object> properties() {
		return properties;
	}

	/** How long the client should wait before retrying, or null. */
	public Duration retryAfter() {
		return retryAfter;
	}
}
