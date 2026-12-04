package io.seatengine.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * A temporary claim by one user on a set of seats.
 *
 * <p>Expiry is evaluated against a "now" that the caller passes in, and callers take that "now"
 * from the database clock ({@code SELECT now()}), the same clock that wrote {@code expires_at}.
 * That way app instances with slightly different clocks always agree on whether a hold expired.
 */
public record Hold(UUID id, UUID eventId, String userId, HoldStatus status, Instant expiresAt, List<String> seatIds) {

	/**
	 * The status a client should see. A hold still marked ACTIVE whose expiry time has passed
	 * counts as EXPIRED even if the background sweeper hasn't processed it yet (lazy expiry).
	 */
	public HoldStatus effectiveStatus(Instant now) {
		return status == HoldStatus.ACTIVE && !now.isBefore(expiresAt) ? HoldStatus.EXPIRED : status;
	}

	/** Whole seconds until expiry for an active hold; 0 once expired or no longer active. */
	public long secondsRemaining(Instant now) {
		if (effectiveStatus(now) != HoldStatus.ACTIVE) {
			return 0;
		}
		return Duration.between(now, expiresAt).toSeconds();
	}

	public boolean isOwnedBy(String candidateUserId) {
		return userId.equals(candidateUserId);
	}

	/**
	 * True when the row still says ACTIVE but the expiry time has passed: the sweeper hasn't
	 * reached this hold yet. Whoever has the hold row locked may expire it on the spot.
	 */
	public boolean isExpiredButUnswept(Instant now) {
		return status == HoldStatus.ACTIVE && effectiveStatus(now) == HoldStatus.EXPIRED;
	}

	/**
	 * Why this hold can't be confirmed at {@code now}, or empty if it can. Uses the effective
	 * status, so a hold past its expiry time is refused even if the sweeper hasn't run yet.
	 * Ownership is checked separately, because it is a 403 and must be checked first.
	 */
	public Optional<ReservationException> confirmationError(Instant now) {
		return switch (effectiveStatus(now)) {
			case ACTIVE -> Optional.empty();
			case EXPIRED -> Optional.of(new ReservationException(ErrorCode.HOLD_EXPIRED, "hold expired at " + expiresAt));
			case RELEASED -> Optional.of(new ReservationException(ErrorCode.HOLD_RELEASED, "hold was released"));
			case CONFIRMED -> Optional.of(new ReservationException(ErrorCode.HOLD_ALREADY_CONFIRMED, "hold is already confirmed"));
		};
	}
}
