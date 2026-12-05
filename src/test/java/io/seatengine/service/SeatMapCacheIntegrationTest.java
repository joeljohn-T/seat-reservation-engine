package io.seatengine.service;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.EventSeat;
import io.seatengine.domain.ReservationException;
import io.seatengine.domain.SeatStatus;
import io.seatengine.infra.ReservationMetrics;
import io.seatengine.support.ConcurrentRunner;
import io.seatengine.support.ConcurrentRunner.Outcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The seat-map cache against a real Redis. Most tests use their own cache instance with a long
 * TTL, so a slow machine can't make an entry expire in the middle of a test.
 */
class SeatMapCacheIntegrationTest extends AbstractIntegrationTest {

	private static final List<EventSeat> AVAILABLE = seatMap(SeatStatus.AVAILABLE);
	private static final List<EventSeat> HELD = seatMap(SeatStatus.HELD);

	@Autowired
	private StringRedisTemplate redis;
	@Autowired
	private JsonMapper json;
	@Autowired
	private ReservationMetrics metrics;
	@Autowired
	private SeatMapCache configuredCache;

	private SeatMapCache cache;
	private UUID eventId;
	private final AtomicInteger loads = new AtomicInteger();

	@BeforeEach
	void setUp() {
		cache = new SeatMapCache(redis, json, metrics, Duration.ofMinutes(1));
		eventId = UUID.randomUUID();
	}

	@Test
	void servesTheCachedMapEvenIfTheSeatsChangedUntilTheEntryExpires() {
		assertThat(cache.get(eventId, counting(() -> AVAILABLE))).isEqualTo(AVAILABLE);

		// The seat is HELD now, but the cache still has the old map: that staleness is the deal.
		assertThat(cache.get(eventId, counting(() -> HELD))).isEqualTo(AVAILABLE);
		assertThat(loads).hasValue(1);
		assertThat(redis.getExpire(SeatMapCache.key(eventId), TimeUnit.MILLISECONDS))
				.isPositive().isLessThanOrEqualTo(60_000);

		redis.delete(SeatMapCache.key(eventId));  // what the TTL running out does
		assertThat(cache.get(eventId, counting(() -> HELD))).isEqualTo(HELD);
		assertThat(loads).hasValue(2);
	}

	@Test
	void theConfiguredCacheExpiresEntriesAfterTheShortTtl() {
		configuredCache.get(eventId, () -> AVAILABLE);

		// reservation.seat-map-cache.ttl is 1s, so the key must disappear on its own.
		// Redis answers -1 for a key without TTL (the bug this guards against) and -2 if it
		// already expired (fine on a slow machine).
		Long ttlMillis = redis.getExpire(SeatMapCache.key(eventId), TimeUnit.MILLISECONDS);
		assertThat(ttlMillis).isNotEqualTo(-1L).isLessThanOrEqualTo(1000);
	}

	@Test
	void concurrentMissesShareOneLoad() {
		List<Outcome<List<EventSeat>>> outcomes = ConcurrentRunner.runConcurrently(50,
				i -> cache.get(eventId, counting(slowly(() -> AVAILABLE))));

		assertThat(outcomes).allSatisfy(o -> {
			assertThat(o.error()).isNull();
			assertThat(o.value()).isEqualTo(AVAILABLE);
		});
		assertThat(loads).as("loader calls for 50 simultaneous misses").hasValue(1);
	}

	@Test
	void aFailedLoadReachesEveryWaiterAndCachesNothing() {
		List<Outcome<List<EventSeat>>> outcomes = ConcurrentRunner.runConcurrently(20,
				i -> cache.get(eventId, counting(slowly(() -> {
					throw new ReservationException(ErrorCode.EVENT_NOT_FOUND, "no such event");
				}))));

		assertThat(outcomes).allSatisfy(o -> assertThat(o.error())
				.isInstanceOfSatisfying(ReservationException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.EVENT_NOT_FOUND)));
		assertThat(loads).hasValue(1);
		assertThat(redis.hasKey(SeatMapCache.key(eventId))).isFalse();
	}

	@Test
	void whenRedisIsDownTheMapComesFromTheLoader() {
		LettuceConnectionFactory deadFactory = new LettuceConnectionFactory(
				new RedisStandaloneConfiguration("localhost", 1),
				LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(500)).build());
		deadFactory.afterPropertiesSet();
		deadFactory.start();
		try {
			SeatMapCache withoutRedis = new SeatMapCache(new StringRedisTemplate(deadFactory), json, metrics,
					Duration.ofMinutes(1));

			assertThat(withoutRedis.get(eventId, counting(() -> AVAILABLE))).isEqualTo(AVAILABLE);
			assertThat(withoutRedis.get(eventId, counting(() -> HELD))).isEqualTo(HELD);
			assertThat(loads).hasValue(2);
		} finally {
			deadFactory.destroy();
		}
	}

	private Supplier<List<EventSeat>> counting(Supplier<List<EventSeat>> loader) {
		return () -> {
			loads.incrementAndGet();
			return loader.get();
		};
	}

	/** Makes the load take long enough that all the concurrent callers arrive while it runs. */
	private static Supplier<List<EventSeat>> slowly(Supplier<List<EventSeat>> loader) {
		return () -> {
			try {
				Thread.sleep(300);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return loader.get();
		};
	}

	private static List<EventSeat> seatMap(SeatStatus status) {
		return List.of(new EventSeat("A-1", "Main", "A", 1, 5000, status),
				new EventSeat("A-2", "Main", "A", 2, 5000, SeatStatus.AVAILABLE));
	}
}
