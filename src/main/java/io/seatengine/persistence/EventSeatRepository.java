package io.seatengine.persistence;

import io.seatengine.domain.EventSeat;
import io.seatengine.domain.SeatCounts;
import io.seatengine.domain.SeatStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.EnumMap;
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
