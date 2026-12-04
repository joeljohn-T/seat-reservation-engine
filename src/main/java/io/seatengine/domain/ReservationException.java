package io.seatengine.domain;

/**
 * A business-rule failure that maps to a client error. The API layer turns it into a
 * Problem Details response using {@link ErrorCode#httpStatus()} and {@link ErrorCode#name()}.
 */
public class ReservationException extends RuntimeException {

	private final ErrorCode code;

	public ReservationException(ErrorCode code, String detail) {
		super(detail);
		this.code = code;
	}

	public ErrorCode code() {
		return code;
	}
}
