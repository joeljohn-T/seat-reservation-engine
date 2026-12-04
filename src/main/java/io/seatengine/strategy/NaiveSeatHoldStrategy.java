package io.seatengine.strategy;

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
 * DELIBERATELY BROKEN. Exists only so the benchmark can show what goes wrong without
 * concurrency control. Never use it for real traffic.
 *
 * <p>It uses "check-then-act": read the seats, decide in Java that they are free, then write.
 * The transaction does not make this safe. Under Postgres' default READ COMMITTED isolation a
 * plain SELECT takes no lock, so many transactions can all see the same seat as AVAILABLE at
 * the same moment.
 *
 * <p>Run it with the {@code naive} profile, which uses a throwaway schema without the
 * booking_seat partial unique index, so the race shows up as real double bookings.
 */
@Component
public class NaiveSeatHoldStrategy implements SeatHoldStrategy {

	private final EventSeatRepository eventSeats;
	private final HoldRepository holds;
	private final TransactionTemplate tx;

	public NaiveSeatHoldStrategy(EventSeatRepository eventSeats, HoldRepository holds, TransactionTemplate tx) {
		this.eventSeats = eventSeats;
		this.holds = holds;
		this.tx = tx;
	}

	@Override
	public String name() {
		return "naive";
	}

	/** Check-then-act without locks. Can hold the same seat for several users at once. */
	@Override
	public HoldResult tryHold(UUID eventId, String userId, List<String> seatIds, Duration ttl) {
		return tx.execute(status -> {
			// CHECK: plain SELECT, no lock taken.
			Map<String, SeatStatus> current = eventSeats.findStatuses(eventId, seatIds);
			List<String> unavailable = seatIds.stream()
					.filter(id -> current.get(id) != SeatStatus.AVAILABLE)
					.toList();
			if (!unavailable.isEmpty()) {
				return new HoldResult.Conflict(unavailable);
			}

			// ---- RACE WINDOW ----
			// Between the SELECT above and the UPDATE below, any number of other transactions
			// can run the same SELECT, see the same seats as AVAILABLE, and decide to take them.

			// ACT: unconditional UPDATE. If another transaction updated the row first, this one
			// waits for its row lock and then overwrites its hold_id anyway: the WHERE clause
			// doesn't re-check the status, so both requests "succeed".
			UUID holdId = UUID.randomUUID();
			eventSeats.markHeldUnconditionally(eventId, seatIds, holdId);
			HoldResult.Held held = holds.insertActive(holdId, eventId, userId, ttl);
			holds.insertSeats(holdId, eventId, seatIds);
			return held;
		});
	}
}
