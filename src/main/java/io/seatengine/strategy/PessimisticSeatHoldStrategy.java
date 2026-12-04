package io.seatengine.strategy;

import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.SeatStatus;
import io.seatengine.persistence.EventSeatRepository;
import io.seatengine.persistence.HoldRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Holds seats by locking them first, then checking, then writing, all in one transaction:
 * <pre>
 * SELECT ... FROM event_seat WHERE event_id=? AND seat_id = ANY(?) ORDER BY seat_id FOR UPDATE
 * </pre>
 *
 * <p><b>Why it is safe:</b> {@code FOR UPDATE} takes the row locks before reading the
 * statuses. A competing transaction blocks on the same rows until this one commits, and then
 * reads the new status (HELD). The check and the write can't be separated, because nobody else
 * can change the rows in between.
 *
 * <p><b>Why sorted order prevents deadlocks:</b> if request 1 locks A then wants B, while
 * request 2 locks B then wants A, each waits for the other forever (Postgres detects this after
 * about a second and kills one). When every request locks rows in the same global order (by
 * seat_id), the request holding the "lowest" contested seat can always proceed, so no cycle of
 * waits can form.
 *
 * <p><b>Why a lock timeout:</b> under a thundering herd, hundreds of requests can queue for one
 * row. {@code lock_timeout} makes each give up after {@code reservation.lock-timeout}, and the
 * API answers 503 CONTENTION, instead of holding a pooled connection indefinitely.
 */
@Component
public class PessimisticSeatHoldStrategy implements SeatHoldStrategy {

	private final EventSeatRepository eventSeats;
	private final HoldRepository holds;
	private final TransactionTemplate tx;
	private final Duration lockTimeout;

	public PessimisticSeatHoldStrategy(EventSeatRepository eventSeats, HoldRepository holds, TransactionTemplate tx,
			ReservationProperties properties) {
		this.eventSeats = eventSeats;
		this.holds = holds;
		this.tx = tx;
		this.lockTimeout = properties.lockTimeout();
	}

	@Override
	public String name() {
		return "pessimistic";
	}

	/**
	 * Locks the seats in sorted order, checks they are all AVAILABLE, then marks them HELD.
	 *
	 * @throws org.springframework.dao.PessimisticLockingFailureException if a lock isn't granted within the lock timeout
	 */
	@Override
	public HoldResult tryHold(UUID eventId, String userId, List<String> seatIds, Duration ttl) {
		return tx.execute(status -> {
			eventSeats.setLocalLockTimeout(lockTimeout);
			Map<String, SeatStatus> locked = eventSeats.lockSeatsInOrder(eventId, seatIds);
			List<String> unavailable = seatIds.stream()
					.filter(id -> locked.get(id) != SeatStatus.AVAILABLE)
					.toList();
			if (!unavailable.isEmpty()) {
				// Nothing written yet; ending the transaction just releases the locks.
				return new HoldResult.Conflict(unavailable);
			}
			UUID holdId = UUID.randomUUID();
			eventSeats.markHeld(eventId, seatIds, holdId);
			HoldResult.Held held = holds.insertActive(holdId, eventId, userId, ttl);
			holds.insertSeats(holdId, eventId, seatIds);
			return held;
		});
	}
}
