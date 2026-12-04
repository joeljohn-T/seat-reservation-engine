package io.seatengine.strategy;

import io.seatengine.persistence.EventSeatRepository;
import io.seatengine.persistence.HoldRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Holds seats with one conditional UPDATE and no explicit locks:
 * <pre>
 * UPDATE event_seat SET status='HELD', hold_id=?, version=version+1, updated_at=now()
 * WHERE event_id=? AND seat_id = ANY(?) AND status='AVAILABLE'
 * </pre>
 *
 * <p><b>Why it is atomic without {@code FOR UPDATE}:</b> an UPDATE in Postgres always takes a
 * row lock on every row it changes. If two transactions target the same AVAILABLE seat, the
 * second one blocks on that row lock. When the first commits, Postgres (in READ COMMITTED)
 * re-reads the newest version of the row and evaluates the WHERE clause again. The seat is now
 * HELD, so {@code status='AVAILABLE'} is false and the row is skipped. The check and the write
 * happen in the same statement, so nothing can slip in between them, unlike the naive strategy.
 *
 * <p><b>All-or-nothing:</b> if fewer rows were updated than seats requested, some seat was
 * taken, and the whole transaction is rolled back, including the seats this request did get.
 *
 * <p>"Optimistic" here means it doesn't lock anything up front: it assumes the seats are
 * probably free and detects a conflict from the affected-row count.
 */
@Component
public class OptimisticSeatHoldStrategy implements SeatHoldStrategy {

	private final EventSeatRepository eventSeats;
	private final HoldRepository holds;
	private final TransactionTemplate tx;

	public OptimisticSeatHoldStrategy(EventSeatRepository eventSeats, HoldRepository holds, TransactionTemplate tx) {
		this.eventSeats = eventSeats;
		this.holds = holds;
		this.tx = tx;
	}

	@Override
	public String name() {
		return "optimistic";
	}

	/** Conditional update; rolls back and reports a conflict if any seat wasn't AVAILABLE. */
	@Override
	public HoldResult tryHold(UUID eventId, String userId, List<String> seatIds, Duration ttl) {
		return tryHold(UUID.randomUUID(), eventId, userId, seatIds, ttl);
	}

	/**
	 * Same as {@link #tryHold(UUID, String, List, Duration)} with a caller-chosen hold id. Used by
	 * {@link RedisSeatHoldStrategy}, which has already written that id into Redis.
	 */
	HoldResult tryHold(UUID holdId, UUID eventId, String userId, List<String> seatIds, Duration ttl) {
		return tx.execute(status -> {
			int updated = eventSeats.holdIfAvailable(eventId, seatIds, holdId);
			if (updated < seatIds.size()) {
				// Work out which seats we did NOT get before rolling back: within this transaction
				// our own updates are still visible.
				List<String> unavailable = new ArrayList<>(seatIds);
				unavailable.removeAll(eventSeats.findSeatIdsHeldBy(eventId, seatIds, holdId));
				status.setRollbackOnly();
				return new HoldResult.Conflict(unavailable);
			}
			// Seats first, hold row second: losers fail at the seat update and never write a hold row.
			HoldResult.Held held = holds.insertActive(holdId, eventId, userId, ttl);
			holds.insertSeats(holdId, eventId, seatIds);
			return held;
		});
	}
}
