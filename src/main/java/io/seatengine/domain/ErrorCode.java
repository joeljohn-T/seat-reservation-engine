package io.seatengine.domain;

/**
 * Stable, machine-readable error codes. Each one is sent to clients as the {@code code}
 * field of an RFC 7807 Problem Details response, so clients can branch on it safely.
 * Never rename a code once it is published.
 */
public enum ErrorCode {
	VALIDATION_FAILED(400),
	MALFORMED_REQUEST(400),
	INVALID_LAYOUT(400),
	MISSING_SECTION_PRICE(400),
	UNKNOWN_SECTION(400),
	VENUE_NOT_FOUND(404),
	EVENT_NOT_FOUND(404),
	INTERNAL_ERROR(500);

	private final int httpStatus;

	ErrorCode(int httpStatus) {
		this.httpStatus = httpStatus;
	}

	public int httpStatus() {
		return httpStatus;
	}
}
