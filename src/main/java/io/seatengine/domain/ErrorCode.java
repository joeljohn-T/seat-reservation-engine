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
	/** The Idempotency-Key header is longer than allowed. (A missing one is {@code MISSING_HEADER}.) */
	INVALID_IDEMPOTENCY_KEY(400),
	/** The mock payment gateway declined the charge. The hold stays active, so the user can retry. */
	PAYMENT_FAILED(402),
	/** The admin token header is missing or wrong. */
	ADMIN_TOKEN_INVALID(401),
	HOLD_NOT_OWNED(403),
	BOOKING_NOT_OWNED(403),
	VENUE_NOT_FOUND(404),
	EVENT_NOT_FOUND(404),
	HOLD_NOT_FOUND(404),
	BOOKING_NOT_FOUND(404),
	/** The admin endpoint is turned off because no admin token is configured. */
	ADMIN_DISABLED(404),
	/** The demo is turned off, or its event doesn't exist. */
	DEMO_NOT_AVAILABLE(404),
	SEAT_UNAVAILABLE(409),
	ACTIVE_HOLD_EXISTS(409),
	EVENT_NOT_ON_SALE(409),
	HOLD_ALREADY_CONFIRMED(409),
	HOLD_RELEASED(409),
	/** Another request with the same Idempotency-Key is still running. Retry later to get its response. */
	IDEMPOTENCY_KEY_IN_PROGRESS(409),
	/** The hold's time ran out (whether or not the expiry sweeper has processed it yet). */
	HOLD_EXPIRED(410),
	/** The Idempotency-Key was already used for a different request (other body or endpoint). */
	IDEMPOTENCY_KEY_REUSED(422),
	/** The user sent hold requests faster than their token bucket allows. See Retry-After. */
	RATE_LIMITED(429),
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
