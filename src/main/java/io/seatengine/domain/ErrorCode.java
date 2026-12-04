package io.seatengine.domain;

/**
 * Stable, machine-readable error codes. Each one is sent to clients as the {@code code}
 * field of an RFC 7807 Problem Details response, so clients can branch on it safely.
 * Never rename a code once it is published.
 */
public enum ErrorCode {
	VALIDATION_FAILED(400),
	MALFORMED_REQUEST(400),
	MISSING_HEADER(400),
	INVALID_LAYOUT(400),
	MISSING_SECTION_PRICE(400),
	UNKNOWN_SECTION(400),
	INVALID_SEAT_SELECTION(400),
	TOO_MANY_SEATS(400),
	UNKNOWN_SEATS(400),
	HOLD_NOT_OWNED(403),
	VENUE_NOT_FOUND(404),
	EVENT_NOT_FOUND(404),
	HOLD_NOT_FOUND(404),
	SEAT_UNAVAILABLE(409),
	ACTIVE_HOLD_EXISTS(409),
	EVENT_NOT_ON_SALE(409),
	HOLD_ALREADY_CONFIRMED(409),
	INTERNAL_ERROR(500),
	/** A lock could not be taken in time (deadlock victim or lock timeout). Safe to retry. */
	CONTENTION(503);

	private final int httpStatus;

	ErrorCode(int httpStatus) {
		this.httpStatus = httpStatus;
	}

	public int httpStatus() {
		return httpStatus;
	}
}
