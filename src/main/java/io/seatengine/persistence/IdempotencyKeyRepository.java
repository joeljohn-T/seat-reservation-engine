package io.seatengine.persistence;

import io.seatengine.domain.IdempotencyRecord;
import io.seatengine.domain.StoredResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Optional;

/**
 * SQL access to {@code idempotency_key}. Every statement runs on its own (auto-commit): the
 * claim must be visible to other requests at once, and no transaction stays open while the
 * request it protects is running.
 */
@Repository
public class IdempotencyKeyRepository {

	private final JdbcTemplate jdbc;

	public IdempotencyKeyRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * The claim step. Inserts a row with no response yet; if a row for this user and key already
	 * exists, inserts nothing. Postgres checks the primary key atomically, so when many requests
	 * with the same key arrive together, exactly one of them gets {@code true}.
	 *
	 * @return whether this call claimed the key
	 */
	public boolean tryClaim(String userId, String key, String requestHash, Duration keyTtl) {
		return jdbc.update("""
				INSERT INTO idempotency_key (key, user_id, request_hash, expires_at)
				VALUES (?, ?, ?, now() + make_interval(secs => ?))
				ON CONFLICT (user_id, key) DO NOTHING
				""", key, userId, requestHash, seconds(keyTtl)) == 1;
	}

	/**
	 * Reads a key. {@code abandonAfter} decides when a row still waiting for its response counts
	 * as abandoned.
	 */
	public Optional<IdempotencyRecord> find(String userId, String key, Duration abandonAfter) {
		return jdbc.query("""
						SELECT request_hash, response_status, response_body::text AS body,
						       response_headers ->> 'Content-Type' AS content_type,
						       response_headers ->> 'Location' AS location,
						       expires_at <= now() AS expired,
						       response_status IS NULL AND created_at <= now() - make_interval(secs => ?) AS abandoned
						FROM idempotency_key
						WHERE user_id = ? AND key = ?
						""",
				(rs, i) -> {
					int status = rs.getInt("response_status");
					StoredResponse response = rs.wasNull() ? null
							: new StoredResponse(status, rs.getString("content_type"), rs.getString("location"),
									rs.getString("body"));
					return new IdempotencyRecord(rs.getString("request_hash"), response, rs.getBoolean("expired"),
							rs.getBoolean("abandoned"));
				},
				seconds(abandonAfter), userId, key).stream().findFirst();
	}

	/**
	 * Saves the response of the request that claimed the key. The body must be JSON or null.
	 * Only a row still waiting for its response is updated, so a response is never overwritten.
	 */
	public void saveResponse(String userId, String key, StoredResponse response) {
		jdbc.update("""
				UPDATE idempotency_key
				SET response_status = ?,
				    response_body = ?::jsonb,
				    response_headers = jsonb_strip_nulls(jsonb_build_object('Content-Type', ?::text, 'Location', ?::text))
				WHERE user_id = ? AND key = ? AND response_status IS NULL
				""", response.status(), response.body(), response.contentType(), response.location(), userId, key);
	}

	/**
	 * Deletes a claim that has no response, so the key can be claimed again. Used when the
	 * request failed in a way that is worth retrying (a 5xx).
	 */
	public void deletePending(String userId, String key) {
		jdbc.update("DELETE FROM idempotency_key WHERE user_id = ? AND key = ? AND response_status IS NULL", userId, key);
	}

	/**
	 * Deletes the key if it has expired. The condition is checked again inside the DELETE, so if
	 * two requests both saw it expired, the second deletes nothing (or nothing that the first
	 * claimed meanwhile, because a fresh claim isn't expired).
	 */
	public void deleteIfExpired(String userId, String key) {
		jdbc.update("DELETE FROM idempotency_key WHERE user_id = ? AND key = ? AND expires_at <= now()", userId, key);
	}

	/**
	 * Deletes the key if it is abandoned (see {@link #find}). As with {@link #deleteIfExpired},
	 * the condition is checked again, so a claim made a moment ago by another request survives.
	 */
	public void deleteIfAbandoned(String userId, String key, Duration abandonAfter) {
		jdbc.update("""
				DELETE FROM idempotency_key
				WHERE user_id = ? AND key = ? AND response_status IS NULL
				  AND created_at <= now() - make_interval(secs => ?)
				""", userId, key, seconds(abandonAfter));
	}

	/**
	 * Deletes up to {@code limit} expired keys.
	 *
	 * @return how many were deleted
	 */
	public int deleteExpired(int limit) {
		return jdbc.update("""
				DELETE FROM idempotency_key
				WHERE (user_id, key) IN (SELECT user_id, key FROM idempotency_key WHERE expires_at <= now() LIMIT ?)
				""", limit);
	}

	private static double seconds(Duration duration) {
		return duration.toMillis() / 1000.0;
	}
}
