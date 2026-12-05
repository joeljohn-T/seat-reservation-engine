package io.seatengine.persistence;

import io.seatengine.domain.Event;
import io.seatengine.domain.EventStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.util.Optional;
import java.util.UUID;

/** SQL access to the {@code event} table. */
@Repository
public class EventRepository {

	private static final RowMapper<Event> EVENT_MAPPER = (rs, i) -> new Event(
			rs.getObject("id", UUID.class),
			rs.getObject("venue_id", UUID.class),
			rs.getString("name"),
			rs.getTimestamp("starts_at").toInstant(),
			EventStatus.valueOf(rs.getString("status")));

	private final JdbcTemplate jdbc;

	public EventRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public void insert(Event event) {
		jdbc.update("INSERT INTO event (id, venue_id, name, starts_at, status) VALUES (?, ?, ?, ?, ?)",
				event.id(), event.venueId(), event.name(), Timestamp.from(event.startsAt()), event.status().name());
	}

	public Optional<Event> findById(UUID eventId) {
		return jdbc.query("SELECT id, venue_id, name, starts_at, status FROM event WHERE id = ?", EVENT_MAPPER, eventId)
				.stream().findFirst();
	}

	/** The oldest event with this exact name, if any (names are not unique in general). */
	public Optional<Event> findByName(String name) {
		return jdbc.query("SELECT id, venue_id, name, starts_at, status FROM event WHERE name = ? ORDER BY starts_at, id LIMIT 1",
				EVENT_MAPPER, name).stream().findFirst();
	}

	/**
	 * Takes a Postgres advisory lock named {@code lockName}, held until the current transaction
	 * ends. Advisory locks lock a name, not a row, so they can guard work on rows that don't exist
	 * yet, such as "create the demo event unless it exists": a second instance doing the same
	 * waits here and then finds the event the first one created.
	 */
	public void lockNameForTransaction(String lockName) {
		jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> {
		}, lockName);
	}
}
