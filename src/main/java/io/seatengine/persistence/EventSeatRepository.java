package io.seatengine.persistence;

import io.seatengine.domain.EventSeat;
import io.seatengine.domain.SeatCounts;
import io.seatengine.domain.SeatStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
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
	 * Returns the hold's seats to AVAILABLE. The {@code hold_id = ?} condition means this can
	 * only ever free seats that this hold still owns, never someone else's.
	 *
	 * @return the number of seats released
	 */
	public int releaseHeldBy(UUID eventId, UUID holdId) {
		return jdbc.update("""
						UPDATE event_seat
						SET status = 'AVAILABLE', hold_id = NULL, version = version + 1, updated_at = now()
						WHERE event_id = ? AND hold_id = ? AND status = 'HELD'
						""",
				eventId, holdId);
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
