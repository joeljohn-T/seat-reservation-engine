package io.seatengine.persistence;

import io.seatengine.domain.Booking;
import io.seatengine.domain.BookingStatus;
import io.seatengine.domain.Hold;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQL access to {@code booking} and {@code booking_seat}.
 *
 * <p>{@code booking_seat.status} is a copy of {@code booking.status}: the partial unique index
 * "one CONFIRMED booking per seat" can only filter on its own table's columns. Every status
 * change therefore updates both tables, in the caller's transaction.
 */
@Repository
public class BookingRepository {

	private final JdbcTemplate jdbc;

	public BookingRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Inserts a CONFIRMED booking for a hold, with one {@code booking_seat} row per seat.
	 *
	 * <p>The seat rows are where the database's last line of defence fires: if any seat already
	 * has a CONFIRMED booking, the unique index {@code booking_seat_one_confirmed_per_seat}
	 * rejects the insert and the whole transaction rolls back.
	 */
	public Booking insertConfirmed(UUID bookingId, Hold hold, long totalCents) {
		Booking booking = jdbc.queryForObject("""
						INSERT INTO booking (id, hold_id, event_id, user_id, total_cents, status)
						VALUES (?, ?, ?, ?, ?, 'CONFIRMED')
						RETURNING created_at
						""",
				(rs, i) -> new Booking(bookingId, hold.id(), hold.eventId(), hold.userId(), totalCents,
						BookingStatus.CONFIRMED, hold.seatIds(), rs.getTimestamp("created_at").toInstant()),
				bookingId, hold.id(), hold.eventId(), hold.userId(), totalCents);
		jdbc.update(con -> {
			var ps = con.prepareStatement("""
					INSERT INTO booking_seat (booking_id, event_id, seat_id, status)
					SELECT ?, ?, s, 'CONFIRMED' FROM unnest(?::text[]) AS s
					""");
			ps.setObject(1, bookingId);
			ps.setObject(2, hold.eventId());
			ps.setArray(3, con.createArrayOf("text", hold.seatIds().toArray()));
			return ps;
		});
		return booking;
	}

	/** Reads a booking without locking it. */
	public Optional<Booking> find(UUID bookingId) {
		return select(bookingId, "");
	}

	/** Reads a booking and locks its row until the transaction ends, so two cancels run one at a time. */
	public Optional<Booking> findForUpdate(UUID bookingId) {
		return select(bookingId, " FOR UPDATE OF b");
	}

	/**
	 * Locks every CONFIRMED booking of the event, in id order (a fixed order, so two callers
	 * can't deadlock on them). Used by the demo reset.
	 */
	public List<Booking> lockConfirmedOfEvent(UUID eventId) {
		return selectBookings("WHERE b.event_id = ? AND b.status = 'CONFIRMED' ORDER BY b.id FOR UPDATE OF b", eventId);
	}

	/** Marks the booking and all its seat rows CANCELLED. */
	public void markCancelled(UUID bookingId) {
		jdbc.update("UPDATE booking SET status = 'CANCELLED' WHERE id = ?", bookingId);
		jdbc.update("UPDATE booking_seat SET status = 'CANCELLED' WHERE booking_id = ?", bookingId);
	}

	private Optional<Booking> select(UUID bookingId, String lockClause) {
		return selectBookings("WHERE b.id = ?" + lockClause, bookingId).stream().findFirst();
	}

	private List<Booking> selectBookings(String whereAndLock, Object... args) {
		return jdbc.query("""
						SELECT b.id, b.hold_id, b.event_id, b.user_id, b.total_cents, b.status, b.created_at,
						       ARRAY(SELECT bs.seat_id FROM booking_seat bs WHERE bs.booking_id = b.id ORDER BY bs.seat_id) AS seat_ids
						FROM booking b
						""" + whereAndLock,
				(rs, i) -> new Booking(
						rs.getObject("id", UUID.class),
						rs.getObject("hold_id", UUID.class),
						rs.getObject("event_id", UUID.class),
						rs.getString("user_id"),
						rs.getLong("total_cents"),
						BookingStatus.valueOf(rs.getString("status")),
						Arrays.asList((String[]) rs.getArray("seat_ids").getArray()),
						rs.getTimestamp("created_at").toInstant()),
				args);
	}
}
