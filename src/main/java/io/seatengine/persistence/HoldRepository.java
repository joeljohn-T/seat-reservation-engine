package io.seatengine.persistence;

import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.Hold;
import io.seatengine.domain.HoldSnapshot;
import io.seatengine.domain.HoldStatus;
import io.seatengine.domain.ReservationException;
import io.seatengine.strategy.HoldResult;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * SQL access to {@code hold} and {@code hold_seat}.
 *
 * <p>All timestamps come from the database clock ({@code now()}), never from the JVM, so
 * several app instances can't disagree about when a hold expires.
 */
@Repository
public class HoldRepository {

	private final JdbcTemplate jdbc;

	public HoldRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Inserts an ACTIVE hold expiring {@code ttl} from now.
	 *
	 * @throws ReservationException {@code ACTIVE_HOLD_EXISTS} when the partial unique index
	 *         {@code hold_one_active_per_user} rejects a second active hold for this user and event
	 */
	public HoldResult.Held insertActive(UUID holdId, UUID eventId, String userId, Duration ttl) {
		try {
			return jdbc.queryForObject("""
							INSERT INTO hold (id, event_id, user_id, status, expires_at)
							VALUES (?, ?, ?, 'ACTIVE', now() + make_interval(secs => ?))
							RETURNING created_at, expires_at
							""",
					(rs, i) -> new HoldResult.Held(holdId,
							rs.getTimestamp("created_at").toInstant(),
							rs.getTimestamp("expires_at").toInstant()),
					holdId, eventId, userId, ttl.toMillis() / 1000.0);
		} catch (DuplicateKeyException e) {
			throw new ReservationException(ErrorCode.ACTIVE_HOLD_EXISTS,
					"user already has an active hold for this event; confirm or release it first");
		}
	}

	public void insertSeats(UUID holdId, UUID eventId, List<String> seatIds) {
		jdbc.update(con -> {
			var ps = con.prepareStatement("""
					INSERT INTO hold_seat (hold_id, event_id, seat_id)
					SELECT ?, ?, s FROM unnest(?::text[]) AS s
					""");
			ps.setObject(1, holdId);
			ps.setObject(2, eventId);
			ps.setArray(3, con.createArrayOf("text", seatIds.toArray()));
			return ps;
		});
	}

	/** Reads a hold without locking it. */
	public Optional<HoldSnapshot> find(UUID holdId) {
		return select(holdId, "");
	}

	/**
	 * Reads a hold and locks its row until the transaction ends ({@code FOR UPDATE}), so two
	 * concurrent operations on the same hold (release vs confirm vs expiry) run one at a time.
	 */
	public Optional<HoldSnapshot> findForUpdate(UUID holdId) {
		return select(holdId, " FOR UPDATE OF h");
	}

	public void updateStatus(UUID holdId, HoldStatus status) {
		jdbc.update("UPDATE hold SET status = ? WHERE id = ?", status.name(), holdId);
	}

	private Optional<HoldSnapshot> select(UUID holdId, String lockClause) {
		return jdbc.query("""
						SELECT h.id, h.event_id, h.user_id, h.status, h.expires_at, now() AS db_now,
						       ARRAY(SELECT hs.seat_id FROM hold_seat hs WHERE hs.hold_id = h.id ORDER BY hs.seat_id) AS seat_ids
						FROM hold h
						WHERE h.id = ?
						""" + lockClause,
				(rs, i) -> new HoldSnapshot(
						new Hold(
								rs.getObject("id", UUID.class),
								rs.getObject("event_id", UUID.class),
								rs.getString("user_id"),
								HoldStatus.valueOf(rs.getString("status")),
								rs.getTimestamp("expires_at").toInstant(),
								Arrays.asList((String[]) rs.getArray("seat_ids").getArray())),
						rs.getTimestamp("db_now").toInstant()),
				holdId).stream().findFirst();
	}
}
