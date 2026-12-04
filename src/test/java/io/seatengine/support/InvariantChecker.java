package io.seatengine.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Java side of the invariant checker. Calls the same {@code seat_invariant_violations()}
 * database function that {@code scripts/check_invariants.sql} uses after load tests.
 */
public final class InvariantChecker {

	public record Violation(String violation, UUID eventId, String seatId, String detail) {
	}

	private InvariantChecker() {
	}

	/** All broken invariants for one event; an empty list means the event's data is consistent. */
	public static List<Violation> violations(JdbcTemplate jdbc, UUID eventId) {
		return jdbc.query("SELECT violation, event_id, seat_id, detail FROM seat_invariant_violations(?)",
				(rs, i) -> new Violation(rs.getString("violation"), rs.getObject("event_id", UUID.class),
						rs.getString("seat_id"), rs.getString("detail")),
				eventId);
	}
}
