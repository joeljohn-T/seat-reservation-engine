package io.seatengine.strategy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Redis as a fast gate in front of Postgres; <b>Postgres remains the source of truth</b>.
 *
 * <ol>
 *   <li>A Lua script atomically checks that none of the seat keys exist and sets them all to
 *       this hold's id with the hold TTL. If any is taken, the request is rejected right there,
 *       without opening a database transaction. Under a thundering herd almost every loser
 *       stops here, which is what makes this strategy cheap.</li>
 *   <li>Only the winners go on to Postgres, which runs the same conditional UPDATE as
 *       {@link OptimisticSeatHoldStrategy}. If Postgres disagrees (Redis was flushed, restarted
 *       or had a stale key), the DB transaction rolls back and a second script deletes our
 *       Redis keys, but only those whose value is still our hold id.</li>
 * </ol>
 *
 * <p><b>Redis is never the only guard.</b> Redis can lose keys (restart, eviction, failover),
 * so a seat that is free in Redis may still be HELD in Postgres; the conditional UPDATE, and the
 * unique index on booking_seat, catch that. The opposite case, a stale key for a seat that is
 * free in Postgres, only causes false conflicts until the key's TTL runs out.
 *
 * <p><b>Redis unavailable:</b> if the gate script can't reach Redis, the request goes straight
 * to the Postgres conditional update. It is slower but still correct, because Postgres alone
 * decides.
 *
 * <p><b>Key lifecycle:</b> a hold writes the keys with the hold TTL. Release and expiry delete
 * them (compare-and-delete), confirm makes them permanent ({@link #seatsBooked}), and
 * cancelling the booking deletes them again.
 *
 * <p><b>Key format:</b> {@code seat:{eventId}:seatId}. The braces are a Redis Cluster hash tag:
 * only the part inside {} is hashed to pick a slot, so every seat key of one event lands in the
 * same slot. A Lua script may only touch keys in a single slot on a cluster, so this keeps the
 * multi-seat script valid there too.
 */
@Component
public class RedisSeatHoldStrategy implements SeatHoldStrategy {

	private static final Logger log = LoggerFactory.getLogger(RedisSeatHoldStrategy.class);

	@SuppressWarnings({"rawtypes", "unchecked"})
	private static final RedisScript<List<Long>> HOLD_SCRIPT =
			(RedisScript) RedisScript.of(new ClassPathResource("redis/hold_seats.lua"), List.class);
	private static final RedisScript<Long> RELEASE_SCRIPT =
			RedisScript.of(new ClassPathResource("redis/release_seats.lua"), Long.class);
	private static final RedisScript<Long> BOOK_SCRIPT =
			RedisScript.of(new ClassPathResource("redis/book_seats.lua"), Long.class);

	private final StringRedisTemplate redis;
	private final OptimisticSeatHoldStrategy database;

	public RedisSeatHoldStrategy(StringRedisTemplate redis, OptimisticSeatHoldStrategy database) {
		this.redis = redis;
		this.database = database;
	}

	@Override
	public String name() {
		return "redis";
	}

	/** Redis gate first; Postgres conditional update for the requests that pass it. */
	@Override
	public HoldResult tryHold(UUID eventId, String userId, List<String> seatIds, Duration ttl) {
		UUID holdId = UUID.randomUUID();
		List<String> keys = keys(eventId, seatIds);

		boolean claimedInRedis;
		try {
			List<Long> taken = redis.execute(HOLD_SCRIPT, keys, holdId.toString(), String.valueOf(ttl.toMillis()));
			if (taken != null && !taken.isEmpty()) {
				return new HoldResult.Conflict(taken.stream().map(i -> seatIds.get(i.intValue() - 1)).toList());
			}
			claimedInRedis = true;
		} catch (DataAccessException e) {
			// Covers connection refused, timeouts and Redis-side errors.
			log.warn("Redis unavailable, holding seats through Postgres only: {}", e.getMessage());
			claimedInRedis = false;
		}

		HoldResult result;
		try {
			result = database.tryHold(holdId, eventId, userId, seatIds, ttl);
		} catch (RuntimeException e) {
			if (claimedInRedis) {
				undoClaim(keys, holdId);
			}
			throw e;
		}
		if (result instanceof HoldResult.Conflict && claimedInRedis) {
			undoClaim(keys, holdId);
		}
		return result;
	}

	/** Deletes the seat keys this hold still owns, so the seats show as free in Redis again. */
	@Override
	public void seatsReleased(UUID eventId, UUID holdId, List<String> seatIds) {
		undoClaim(keys(eventId, seatIds), holdId);
	}

	/**
	 * Removes the TTL from the booked seats' keys (or recreates missing ones), so they keep
	 * rejecting requests until the booking is cancelled.
	 */
	@Override
	public void seatsBooked(UUID eventId, UUID holdId, List<String> seatIds) {
		try {
			redis.execute(BOOK_SCRIPT, keys(eventId, seatIds), holdId.toString());
		} catch (DataAccessException e) {
			// Safe to ignore: without the keys, requests for these seats reach Postgres, whose
			// conditional update rejects them. Slower, never wrong.
			log.warn("Could not make Redis seat keys permanent for hold {}: {}", holdId, e.getMessage());
		}
	}

	private void undoClaim(List<String> keys, UUID holdId) {
		try {
			redis.execute(RELEASE_SCRIPT, keys, holdId.toString());
		} catch (DataAccessException e) {
			// Safe to ignore: the keys expire on their own after the hold TTL. Until then they
			// can only cause false conflicts, never a double booking.
			log.warn("Could not remove Redis seat keys for hold {}: {}", holdId, e.getMessage());
		}
	}

	static List<String> keys(UUID eventId, List<String> seatIds) {
		return seatIds.stream().map(seatId -> "seat:{" + eventId + "}:" + seatId).toList();
	}
}
