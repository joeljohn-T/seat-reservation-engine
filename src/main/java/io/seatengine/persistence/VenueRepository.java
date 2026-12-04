package io.seatengine.persistence;

import io.seatengine.domain.VenueLayout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** SQL access to {@code venue} and {@code venue_seat}. */
@Repository
public class VenueRepository {

	private final JdbcTemplate jdbc;

	public VenueRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public void insert(UUID id, String name) {
		jdbc.update("INSERT INTO venue (id, name) VALUES (?, ?)", id, name);
	}

	/**
	 * Inserts all seats in one statement: the columns are sent as Postgres arrays and
	 * {@code unnest} turns them back into rows. One round trip instead of one per seat.
	 */
	public void insertSeats(UUID venueId, List<VenueLayout.Seat> seats) {
		String[] seatIds = new String[seats.size()];
		String[] sections = new String[seats.size()];
		String[] rows = new String[seats.size()];
		Integer[] numbers = new Integer[seats.size()];
		for (int i = 0; i < seats.size(); i++) {
			VenueLayout.Seat seat = seats.get(i);
			seatIds[i] = seat.seatId();
			sections[i] = seat.section();
			rows[i] = seat.rowLabel();
			numbers[i] = seat.seatNumber();
		}
		jdbc.update(con -> {
			var ps = con.prepareStatement("""
					INSERT INTO venue_seat (venue_id, seat_id, section, row_label, seat_number)
					SELECT ?, s.seat_id, s.section, s.row_label, s.seat_number
					FROM unnest(?::text[], ?::text[], ?::text[], ?::int[]) AS s(seat_id, section, row_label, seat_number)
					""");
			ps.setObject(1, venueId);
			ps.setArray(2, con.createArrayOf("text", seatIds));
			ps.setArray(3, con.createArrayOf("text", sections));
			ps.setArray(4, con.createArrayOf("text", rows));
			ps.setArray(5, con.createArrayOf("int4", numbers));
			return ps;
		});
	}

	public boolean exists(UUID venueId) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
				"SELECT EXISTS (SELECT 1 FROM venue WHERE id = ?)", Boolean.class, venueId));
	}

	public Set<String> findSectionNames(UUID venueId) {
		return new HashSet<>(jdbc.queryForList(
				"SELECT DISTINCT section FROM venue_seat WHERE venue_id = ?", String.class, venueId));
	}
}
