package io.seatengine.domain;

import java.util.Map;

/**
 * A business-rule failure that maps to a client error. The API layer turns it into a
 * Problem Details response using {@link ErrorCode#httpStatus()} and {@link ErrorCode#name()},
 * plus any extra {@link #properties()} (for example the list of unavailable seats).
 */
public class ReservationException extends RuntimeException {

	private final ErrorCode code;
	private final Map<String, Object> properties;

	public ReservationException(ErrorCode code, String detail) {
		this(code, detail, Map.of());
	}

	public ReservationException(ErrorCode code, String detail, Map<String, Object> properties) {
		super(detail);
		this.code = code;
		this.properties = Map.copyOf(properties);
	}

	public ErrorCode code() {
		return code;
	}

	public Map<String, Object> properties() {
		return properties;
	}
}
