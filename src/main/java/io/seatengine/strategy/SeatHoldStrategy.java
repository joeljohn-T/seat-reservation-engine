package io.seatengine.strategy;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * One way of turning AVAILABLE seats into HELD seats when many requests compete for them.
 * The implementation in use is chosen with {@code reservation.strategy}.
 *
 * <p>Contract every implementation must keep (except the deliberately broken {@code naive}):
 * <ul>
 *   <li><b>All-or-nothing:</b> either every requested seat ends up HELD by one new ACTIVE hold,
 *       or no seat changes and no hold exists.</li>
 *   <li><b>No double holds:</b> however many requests race for a seat, at most one succeeds.</li>
 * </ul>
 * The strategy owns its transaction, because where the transaction starts and what it locks
 * is exactly what makes the strategies different.
 */
public interface SeatHoldStrategy {

	/** The value of {@code reservation.strategy} that selects this implementation. */
	String name();

	/**
	 * Tries to hold all {@code seatIds} for {@code userId}.
	 *
	 * @param seatIds validated, de-duplicated and sorted seat ids (see {@link io.seatengine.domain.HoldRules})
	 * @param ttl     how long the hold lasts
	 * @return {@link HoldResult.Held} on success, {@link HoldResult.Conflict} listing the seats that weren't available
	 * @throws io.seatengine.domain.ReservationException {@code ACTIVE_HOLD_EXISTS} if the user already has an active hold for the event
	 */
	HoldResult tryHold(UUID eventId, String userId, List<String> seatIds, Duration ttl);

	/**
	 * Called after a transaction that returned a hold's seats to AVAILABLE (release, expiry,
	 * cancellation) has committed. Strategies that keep state outside Postgres clean it up here;
	 * the default does nothing.
	 */
	default void seatsReleased(UUID eventId, UUID holdId, List<String> seatIds) {
	}

	/**
	 * Called after the transaction that turned a hold's seats into BOOKED seats has committed.
	 * Strategies that keep state outside Postgres make it permanent here; the default does nothing.
	 */
	default void seatsBooked(UUID eventId, UUID holdId, List<String> seatIds) {
	}
}
