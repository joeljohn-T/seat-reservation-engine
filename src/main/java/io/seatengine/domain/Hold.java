package io.seatengine.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
}
