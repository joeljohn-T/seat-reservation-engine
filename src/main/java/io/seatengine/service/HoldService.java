package io.seatengine.service;

import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.Event;
import io.seatengine.domain.EventStatus;
import io.seatengine.domain.Hold;
import io.seatengine.domain.HoldRules;
import io.seatengine.domain.HoldStatus;
import io.seatengine.domain.ReservationException;
import io.seatengine.persistence.EventRepository;
import io.seatengine.persistence.EventSeatRepository;
import io.seatengine.persistence.HoldRepository;
import io.seatengine.domain.HoldSnapshot;
import io.seatengine.strategy.HoldResult;
import io.seatengine.strategy.SeatHoldStrategies;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Hold use cases: create (through the active {@link io.seatengine.strategy.SeatHoldStrategy}),
 * read and release.
 */
@Service
public class HoldService {

	private final SeatHoldStrategies strategies;
	private final ReservationProperties properties;
	private final EventRepository events;
	private final EventSeatRepository eventSeats;
	private final HoldRepository holds;
	private final TransactionTemplate tx;

	public HoldService(SeatHoldStrategies strategies, ReservationProperties properties, EventRepository events,
			EventSeatRepository eventSeats, HoldRepository holds, TransactionTemplate tx) {
		this.strategies = strategies;
		this.properties = properties;
		this.events = events;
		this.eventSeats = eventSeats;
		this.holds = holds;
		this.tx = tx;
	}

	/**
	 * Holds all requested seats for the user, or none of them.
	 *
	 * <p>Not {@code @Transactional}: the strategy controls its own transaction (and the Redis
	 * strategy does work outside of it).
	 *
	 * @throws ReservationException {@code INVALID_SEAT_SELECTION}, {@code TOO_MANY_SEATS}, {@code EVENT_NOT_FOUND},
	 *         {@code EVENT_NOT_ON_SALE}, {@code UNKNOWN_SEATS}, {@code SEAT_UNAVAILABLE} or {@code ACTIVE_HOLD_EXISTS}
	 */
	public HoldSnapshot createHold(UUID eventId, String userId, List<String> requestedSeatIds) {
		List<String> seatIds = HoldRules.normalizeSeatIds(requestedSeatIds, properties.maxSeatsPerHold());
		Event event = events.findById(eventId)
				.orElseThrow(() -> new ReservationException(ErrorCode.EVENT_NOT_FOUND, "event " + eventId + " does not exist"));
		if (event.status() != EventStatus.ON_SALE) {
			throw new ReservationException(ErrorCode.EVENT_NOT_ON_SALE, "event is " + event.status() + ", not ON_SALE");
		}

		HoldResult result = strategies.active().tryHold(eventId, userId, seatIds, properties.holdTtl());
		return switch (result) {
			case HoldResult.Held held -> new HoldSnapshot(
					new Hold(held.holdId(), eventId, userId, HoldStatus.ACTIVE, held.expiresAt(), seatIds), held.now());
			case HoldResult.Conflict conflict -> throw conflictError(eventId, conflict.unavailableSeatIds());
		};
	}

	/**
	 * Returns a hold owned by the caller, with its status evaluated lazily against the DB clock.
	 *
	 * @throws ReservationException {@code HOLD_NOT_FOUND} or {@code HOLD_NOT_OWNED}
	 */
	@Transactional(readOnly = true)
	public HoldSnapshot getHold(UUID holdId, String userId) {
		HoldSnapshot snapshot = holds.find(holdId).orElseThrow(() -> notFound(holdId));
		requireOwner(snapshot.hold(), userId);
		return snapshot;
	}

	/**
	 * Releases an active hold early and returns its seats to AVAILABLE. Releasing a hold that
	 * already ended (released or expired) does nothing, so DELETE stays idempotent.
	 *
	 * <p>The hold row is locked first ({@code FOR UPDATE}), so a release can't interleave with a
	 * confirm or the expiry sweeper working on the same hold. Once the transaction has committed,
	 * the active strategy is told so it can clear any state it keeps outside Postgres (Redis keys).
	 *
	 * @throws ReservationException {@code HOLD_NOT_FOUND}, {@code HOLD_NOT_OWNED} or {@code HOLD_ALREADY_CONFIRMED}
	 */
	public void releaseHold(UUID holdId, String userId) {
		Hold released = tx.execute(status -> {
			Hold hold = holds.findForUpdate(holdId).orElseThrow(() -> notFound(holdId)).hold();
			requireOwner(hold, userId);
			return switch (hold.status()) {
				case CONFIRMED -> throw new ReservationException(ErrorCode.HOLD_ALREADY_CONFIRMED,
						"hold was confirmed; cancel the booking instead");
				case RELEASED, EXPIRED -> null;  // already over: nothing to do
				case ACTIVE -> {
					eventSeats.releaseHeldBy(hold.eventId(), holdId);
					holds.updateStatus(holdId, HoldStatus.RELEASED);
					yield hold;
				}
			};
		});
		if (released != null) {
			strategies.active().seatsReleased(released.eventId(), released.id(), released.seatIds());
		}
	}

	/** Seats that don't exist get a 400 (client bug); seats taken by someone else get a 409. */
	private ReservationException conflictError(UUID eventId, List<String> unavailable) {
		List<String> unknown = eventSeats.findMissingSeatIds(eventId, unavailable);
		if (!unknown.isEmpty()) {
			return new ReservationException(ErrorCode.UNKNOWN_SEATS, "seats " + unknown + " do not exist for this event",
					Map.of("unknownSeats", unknown));
		}
		return new ReservationException(ErrorCode.SEAT_UNAVAILABLE, "seats " + unavailable + " are not available",
				Map.of("unavailableSeats", unavailable));
	}

	private static void requireOwner(Hold hold, String userId) {
		if (!hold.isOwnedBy(userId)) {
			throw new ReservationException(ErrorCode.HOLD_NOT_OWNED, "hold belongs to another user");
		}
	}

	private static ReservationException notFound(UUID holdId) {
		return new ReservationException(ErrorCode.HOLD_NOT_FOUND, "hold " + holdId + " does not exist");
	}
}
