package io.seatengine.service;

import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.EventSeat;
import io.seatengine.infra.ReservationMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Redis cache for seat maps, the most frequent read (a busy event page polls it constantly).
 *
 * <h2>Freshness: a short TTL, no invalidation</h2>
 * A cached map lives for {@code reservation.seat-map-cache.ttl} (1 second by default) and is
 * then rebuilt from Postgres. Holds, releases and bookings do not invalidate it, so a client
 * may see a map up to about one second old. That is acceptable because <b>nothing that decides
 * who gets a seat ever reads this cache</b>: every strategy checks the seats against Postgres
 * (or the Redis seat keys, then Postgres) at the moment of the hold. The worst a stale map can
 * do is show a seat as free that was just taken; the hold then fails with 409 and the user
 * picks another seat. In exchange, an event with thousands of viewers costs Postgres about one
 * seat-map query per second instead of one per viewer.
 *
 * <h2>Stampede protection: single flight</h2>
 * When an entry expires, every request that arrives before it is rebuilt sees a miss. Without
 * protection, all of them would run the same seat-map query at once (a cache stampede), exactly
 * when the event is busiest. Here, the first request to miss becomes the "leader": it registers
 * a future in {@link #inFlight}, loads the map and writes it to Redis. Requests that miss while
 * the leader is working find its future and wait for that result instead of querying.
 *
 * <p><b>Why it is thread-safe:</b> {@link ConcurrentHashMap#putIfAbsent} is atomic, so exactly
 * one request per event becomes the leader. The leader completes the future (with the map or
 * its error) before removing it, so every waiter is woken up. Waiting on a future is cheap with
 * virtual threads: the waiting thread is unmounted and holds no database connection.
 *
 * <p>The single flight is per application instance. With N instances, at most N rebuilds of one
 * event happen per TTL, which is still a small, fixed number. A Redis lock would bring it down
 * to one, at the cost of extra round trips and lock-expiry handling; it isn't needed at this size.
 *
 * <p><b>Redis unavailable:</b> reads and writes to Redis that fail are logged and treated as a
 * miss, so the seat map comes from Postgres (single flight still applies). Slower, never wrong.
 */
@Component
public class SeatMapCache {

	private static final Logger log = LoggerFactory.getLogger(SeatMapCache.class);
	private static final TypeReference<List<EventSeat>> SEAT_LIST = new TypeReference<>() {
	};

	private final StringRedisTemplate redis;
	private final JsonMapper json;
	private final ReservationMetrics metrics;
	private final Duration ttl;
	/** Rebuilds in progress on this instance, one per event at most. */
	private final ConcurrentHashMap<UUID, CompletableFuture<List<EventSeat>>> inFlight = new ConcurrentHashMap<>();

	@Autowired
	public SeatMapCache(StringRedisTemplate redis, JsonMapper json, ReservationMetrics metrics,
			ReservationProperties properties) {
		this(redis, json, metrics, properties.seatMapCache().ttl());
	}

	SeatMapCache(StringRedisTemplate redis, JsonMapper json, ReservationMetrics metrics, Duration ttl) {
		this.redis = redis;
		this.json = json;
		this.metrics = metrics;
		this.ttl = ttl;
	}

	/**
	 * Returns the event's seat map from the cache, or from {@code loader} on a miss. On a miss,
	 * at most one {@code loader} call per event runs at a time on this instance; concurrent
	 * misses share its result, or its exception.
	 *
	 * @param loader reads the seat map from Postgres; may throw (e.g. EVENT_NOT_FOUND), in
	 *               which case nothing is cached and the error reaches every waiting caller
	 */
	public List<EventSeat> get(UUID eventId, Supplier<List<EventSeat>> loader) {
		String key = key(eventId);
		String cached = read(key);
		if (cached != null) {
			metrics.seatMapCacheRead(true);
			return json.readValue(cached, SEAT_LIST);
		}
		metrics.seatMapCacheRead(false);

		CompletableFuture<List<EventSeat>> mine = new CompletableFuture<>();
		CompletableFuture<List<EventSeat>> leader = inFlight.putIfAbsent(eventId, mine);
		if (leader != null) {
			return await(leader);
		}
		try {
			List<EventSeat> seats = loader.get();
			write(key, seats);
			mine.complete(seats);
			return seats;
		} catch (RuntimeException | Error e) {
			// Always complete the future, or the waiting requests would hang forever.
			mine.completeExceptionally(e);
			throw e;
		} finally {
			// Removed only after the Redis write, so a later miss finds the new entry instead
			// of starting a second rebuild.
			inFlight.remove(eventId, mine);
		}
	}

	/**
	 * Drops the cached map, so the next read rebuilds it. Only the demo reset uses this: it changes
	 * every seat at once, and clients reload the map right after it.
	 */
	public void evict(UUID eventId) {
		try {
			redis.delete(key(eventId));
		} catch (DataAccessException e) {
			log.warn("Seat-map cache evict failed (the entry expires on its own): {}", e.getMessage());
		}
	}

	static String key(UUID eventId) {
		return "seatmap:{" + eventId + "}";
	}

	private String read(String key) {
		try {
			return redis.opsForValue().get(key);
		} catch (DataAccessException e) {
			log.warn("Seat-map cache read failed, using Postgres: {}", e.getMessage());
			return null;
		}
	}

	private void write(String key, List<EventSeat> seats) {
		try {
			redis.opsForValue().set(key, json.writeValueAsString(seats), ttl);
		} catch (DataAccessException e) {
			log.warn("Seat-map cache write failed: {}", e.getMessage());
		}
	}

	/** Waits for the leader's result, rethrowing its exception unchanged (e.g. EVENT_NOT_FOUND). */
	private static List<EventSeat> await(CompletableFuture<List<EventSeat>> leader) {
		try {
			return leader.join();
		} catch (CompletionException e) {
			if (e.getCause() instanceof RuntimeException cause) {
				throw cause;
			}
			if (e.getCause() instanceof Error cause) {
				throw cause;
			}
			throw e;
		}
	}
}
