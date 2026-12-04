package io.seatengine.strategy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Outcome of {@link SeatHoldStrategy#tryHold}: either every seat was held, or none was. */
public sealed interface HoldResult {

	/**
	 * All seats are now HELD by a new ACTIVE hold.
	 *
	 * @param now the database time when the hold was created (the clock expiry is measured against)
	 */
	record Held(UUID holdId, Instant now, Instant expiresAt) implements HoldResult {
	}

	/** Nothing was held because these seats were not available (or don't exist). */
	record Conflict(List<String> unavailableSeatIds) implements HoldResult {
	}
}
