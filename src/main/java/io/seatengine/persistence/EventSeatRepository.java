package io.seatengine.persistence;

import io.seatengine.domain.EventSeat;
import io.seatengine.domain.SeatCounts;
import io.seatengine.domain.SeatStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** SQL access to {@code event_seat}, the table the concurrency strategies compete on. */
@Repository
public class EventSeatRepository {

	private final JdbcTemplate jdbc;

	public EventSeatRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Copies the venue's layout into one AVAILABLE event_seat row per seat, pricing each seat
	 * by its section. Prices are passed as two parallel arrays and joined on the section name,
	 * so the whole event is created in one statement however many seats the venue has.
	 *
	 * @return the number of seat rows created
	 */
	public int createSeatsFromVenue(UUID eventId, UUID venueId, Map<String, Integer> sectionPrices) {
		String[] sections = sectionPrices.keySet().toArray(String[]::new);
		Integer[] prices = new Integer[sections.length];
		for (int i = 0; i < sections.length; i++) {
			prices[i] = sectionPrices.get(sections[i]);
		}
		return jdbc.update(con -> {
			var ps = con.prepareStatement("""
					INSERT INTO event_seat (event_id, seat_id, section, row_label, seat_number, price_cents)
					SELECT ?, vs.seat_id, vs.section, vs.row_label, vs.seat_number, p.price_cents
					FROM venue_seat vs
					JOIN unnest(?::text[], ?::int[]) AS p(section, price_cents) ON p.section = vs.section
					WHERE vs.venue_id = ?
					""");
			ps.setObject(1, eventId);
			ps.setArray(2, con.createArrayOf("text", sections));
			ps.setArray(3, con.createArrayOf("int4", prices));
			ps.setObject(4, venueId);
			return ps;
		});
	}

	/** The seat map, ordered the way a venue is drawn: section, then row, then seat number. */
	public List<EventSeat> findSeatMap(UUID eventId) {
		return jdbc.query("""
						SELECT seat_id, section, row_label, seat_number, price_cents, status
						FROM event_seat
						WHERE event_id = ?
						ORDER BY section, row_label, seat_number
						""",
				(rs, i) -> new EventSeat(
						rs.getString("seat_id"),
						rs.getString("section"),
						rs.getString("row_label"),
						rs.getInt("seat_number"),
						rs.getInt("price_cents"),
						SeatStatus.valueOf(rs.getString("status"))),
				eventId);
	}

	/** Current status of each requested seat, read without any lock. Missing seats are absent from the map. */
	public Map<String, SeatStatus> findStatuses(UUID eventId, List<String> seatIds) {
		Map<String, SeatStatus> statuses = new HashMap<>();
		jdbc.query("SELECT seat_id, status FROM event_seat WHERE event_id = ? AND seat_id = ANY(?)",
				rs -> {
					statuses.put(rs.getString("seat_id"), SeatStatus.valueOf(rs.getString("status")));
				},
				eventId, seatIds.toArray(String[]::new));
		return statuses;
	}

	/**
	 * Locks the requested seat rows ({@code FOR UPDATE}) in seat_id order and returns their
	 * statuses. Other writers to these rows wait until the current transaction ends.
	 *
	 * <p>With ORDER BY, Postgres locks rows one at a time in the sorted order, so every
	 * transaction calling this acquires overlapping locks in the same order (see
	 * {@link io.seatengine.strategy.PessimisticSeatHoldStrategy} for why that prevents deadlocks).
	 */
	public Map<String, SeatStatus> lockSeatsInOrder(UUID eventId, List<String> seatIds) {
		Map<String, SeatStatus> statuses = new HashMap<>();
		jdbc.query("""
						SELECT seat_id, status FROM event_seat
						WHERE event_id = ? AND seat_id = ANY(?)
						ORDER BY seat_id
						FOR UPDATE
						""",
				rs -> {
					statuses.put(rs.getString("seat_id"), SeatStatus.valueOf(rs.getString("status")));
				},
				eventId, seatIds.toArray(String[]::new));
		return statuses;
	}

	/** Marks seats HELD. Only safe when the caller already holds their row locks. */
	public void markHeld(UUID eventId, List<String> seatIds, UUID holdId) {
		jdbc.update("""
						UPDATE event_seat
						SET status = 'HELD', hold_id = ?, version = version + 1, updated_at = now()
						WHERE event_id = ? AND seat_id = ANY(?)
						""",
				holdId, eventId, seatIds.toArray(String[]::new));
	}

	/**
	 * Sets Postgres' {@code lock_timeout} for the current transaction only ({@code is_local = true}),
	 * so a statement waiting for a row lock longer than this fails instead of blocking forever.
	 */
	public void setLocalLockTimeout(Duration timeout) {
		jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, timeout.toMillis() + "ms");
	}

	/**
	 * NAIVE ONLY. Marks the seats HELD with no condition on their current status, overwriting
	 * whatever hold was there. Correct strategies never call this.
	 */
	public void markHeldUnconditionally(UUID eventId, List<String> seatIds, UUID holdId) {
		jdbc.update("""
						UPDATE event_seat
						SET status = 'HELD', hold_id = ?, version = version + 1, updated_at = now()
						WHERE event_id = ? AND seat_id = ANY(?)
						""",
				holdId, eventId, seatIds.toArray(String[]::new));
	}

	/**
	 * The conditional update at the heart of the optimistic strategy: only rows that are still
	 * AVAILABLE are changed. See {@link io.seatengine.strategy.OptimisticSeatHoldStrategy} for
	 * why this is atomic.
	 *
	 * @return how many seats were held; fewer than requested means some were taken
	 */
	public int holdIfAvailable(UUID eventId, List<String> seatIds, UUID holdId) {
		return jdbc.update("""
						UPDATE event_seat
						SET status = 'HELD', hold_id = ?, version = version + 1, updated_at = now()
						WHERE event_id = ? AND seat_id = ANY(?) AND status = 'AVAILABLE'
						""",
				holdId, eventId, seatIds.toArray(String[]::new));
	}

	/** Which of {@code seatIds} are currently held by {@code holdId} (visible to the current transaction). */
	public List<String> findSeatIdsHeldBy(UUID eventId, List<String> seatIds, UUID holdId) {
		return jdbc.queryForList(
				"SELECT seat_id FROM event_seat WHERE event_id = ? AND seat_id = ANY(?) AND hold_id = ?",
				String.class, eventId, seatIds.toArray(String[]::new), holdId);
	}

	/** Which of {@code seatIds} don't exist for this event at all. */
	public List<String> findMissingSeatIds(UUID eventId, List<String> seatIds) {
		return jdbc.queryForList("""
						SELECT s FROM unnest(?::text[]) AS s
						WHERE NOT EXISTS (SELECT 1 FROM event_seat es WHERE es.event_id = ? AND es.seat_id = s)
						ORDER BY s
						""",
				String.class, seatIds.toArray(String[]::new), eventId);
	}

	/**
	 * Returns every seat still HELD by one of these holds to AVAILABLE (release and expiry).
	 * The {@code hold_id} condition means this can only free seats a hold still owns, never
	 * someone else's. The caller must hold the holds' row locks.
	 *
	 * <p><b>Lock order:</b> the seat rows are first locked sorted by (event_id, seat_id), the same
	 * order the pessimistic strategy locks in. A plain UPDATE would lock rows in whatever order the
	 * plan visits them; with a batch of many holds that could be, say, B-1 then A-1 while a
	 * pessimistic hold locks A-1 then waits for B-1: a deadlock. One shared order makes that
	 * cycle impossible. Seats are found through {@code hold_seat}, so only the holds' own seats are
	 * read, not every seat of the event.
	 *
	 * @return the number of seats released
	 */
	public int releaseSeatsOfHolds(Collection<UUID> holdIds) {
		return jdbc.update("""
						WITH locked AS (
						    SELECT es.event_id, es.seat_id
						    FROM hold_seat hs
						    JOIN event_seat es ON es.event_id = hs.event_id AND es.seat_id = hs.seat_id
						    WHERE hs.hold_id = ANY(?::uuid[]) AND es.hold_id = hs.hold_id AND es.status = 'HELD'
						    ORDER BY es.event_id, es.seat_id
						    FOR UPDATE OF es
						)
						UPDATE event_seat es
						SET status = 'AVAILABLE', hold_id = NULL, version = version + 1, updated_at = now()
						FROM locked
						WHERE es.event_id = locked.event_id AND es.seat_id = locked.seat_id
						""",
				(Object) SqlArrays.uuids(holdIds));
	}

	/**
	 * Returns every seat of the event that isn't AVAILABLE to AVAILABLE (the demo reset). The rows
	 * are locked first in (event_id, seat_id) order, the order every other seat write uses. The
	 * caller must already hold the locks of the event's active holds and confirmed bookings.
	 *
	 * @return the number of seats freed
	 */
	public int releaseAllSeats(UUID eventId) {
		return jdbc.update("""
						WITH locked AS (
						    SELECT event_id, seat_id FROM event_seat
						    WHERE event_id = ? AND status <> 'AVAILABLE'
						    ORDER BY event_id, seat_id
						    FOR UPDATE
						)
						UPDATE event_seat es
						SET status = 'AVAILABLE', hold_id = NULL, booking_id = NULL, version = version + 1, updated_at = now()
						FROM locked
						WHERE es.event_id = locked.event_id AND es.seat_id = locked.seat_id
						""",
				eventId);
	}

	/** Ids of the event's AVAILABLE seats right now, read from Postgres (not the seat-map cache). */
	public List<String> findAvailableSeatIds(UUID eventId) {
		return jdbc.queryForList("SELECT seat_id FROM event_seat WHERE event_id = ? AND status = 'AVAILABLE' ORDER BY seat_id",
				String.class, eventId);
	}

	/** Sum of the seats' prices: what a hold costs. */
	public long totalPriceCents(UUID eventId, List<String> seatIds) {
		return jdbc.queryForObject(
				"SELECT coalesce(sum(price_cents), 0) FROM event_seat WHERE event_id = ? AND seat_id = ANY(?)",
				Long.class, eventId, seatIds.toArray(String[]::new));
	}

	/**
	 * Turns the hold's seats into BOOKED seats of the booking. Only seats still HELD by this hold
	 * change. Call {@link #lockSeatsInOrder} first, in the same transaction, so the row locks are
	 * taken in the shared order (see {@link #releaseSeatsOfHolds}).
	 *
	 * @return the number of seats booked; anything less than {@code seatIds.size()} means the hold
	 *         no longer owns all its seats
	 */
	public int bookHeldSeats(UUID eventId, List<String> seatIds, UUID holdId, UUID bookingId) {
		return jdbc.update("""
						UPDATE event_seat
						SET status = 'BOOKED', booking_id = ?, hold_id = NULL, version = version + 1, updated_at = now()
						WHERE event_id = ? AND seat_id = ANY(?) AND hold_id = ? AND status = 'HELD'
						""",
				bookingId, eventId, seatIds.toArray(String[]::new), holdId);
	}

	/**
	 * Returns a cancelled booking's seats to AVAILABLE. Only seats still BOOKED by this booking
	 * change. Call {@link #lockSeatsInOrder} first, as for {@link #bookHeldSeats}.
	 *
	 * @return the number of seats freed
	 */
	public int releaseBookedSeats(UUID eventId, List<String> seatIds, UUID bookingId) {
		return jdbc.update("""
						UPDATE event_seat
						SET status = 'AVAILABLE', booking_id = NULL, version = version + 1, updated_at = now()
						WHERE event_id = ? AND seat_id = ANY(?) AND booking_id = ? AND status = 'BOOKED'
						""",
				eventId, seatIds.toArray(String[]::new), bookingId);
	}

	public SeatCounts countByStatus(UUID eventId) {
		Map<SeatStatus, Integer> counts = new EnumMap<>(SeatStatus.class);
		jdbc.query("SELECT status, count(*) AS n FROM event_seat WHERE event_id = ? GROUP BY status",
				rs -> {
					counts.put(SeatStatus.valueOf(rs.getString("status")), rs.getInt("n"));
				},
				eventId);
		return new SeatCounts(
				counts.getOrDefault(SeatStatus.AVAILABLE, 0),
				counts.getOrDefault(SeatStatus.HELD, 0),
				counts.getOrDefault(SeatStatus.BOOKED, 0));
	}
}
