package io.seatengine.strategy;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.domain.ReservationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Redis-specific behaviour: fast rejection, rollback when Postgres disagrees, cleanup, outage. */
class RedisSeatHoldStrategyIntegrationTest extends AbstractIntegrationTest {

	private static final Duration TTL = Duration.ofMinutes(10);

	@Autowired
	private RedisSeatHoldStrategy strategy;

	@Autowired
	private OptimisticSeatHoldStrategy optimistic;

	@Autowired
	private StringRedisTemplate redis;

	private UUID eventId;

	@BeforeEach
	void createEvent() {
		eventId = createEvent(createVenue(1, 5).id()).id();
	}

	@Test
	void successWritesOneKeyPerSeatWithHoldIdAndTtl() {
		HoldResult.Held held = (HoldResult.Held) strategy.tryHold(eventId, "alice", List.of("R0-1", "R0-2"), TTL);

		assertThat(redis.opsForValue().get(key("R0-1"))).isEqualTo(held.holdId().toString());
		assertThat(redis.getExpire(key("R0-2"), TimeUnit.SECONDS)).isBetween(590L, 600L);
		assertThat(seatStatus("R0-1")).isEqualTo("HELD");
	}

	@Test
	void takenKeyIsRejectedInRedisWithoutTouchingPostgres() {
		redis.opsForValue().set(key("R0-3"), "someone-else");

		HoldResult result = strategy.tryHold(eventId, "alice", List.of("R0-2", "R0-3"), TTL);

		assertThat(result).isEqualTo(new HoldResult.Conflict(List.of("R0-3")));
		// The stale key wins even though Postgres says AVAILABLE: a false conflict, never a double hold.
		assertThat(seatStatus("R0-3")).isEqualTo("AVAILABLE");
		assertThat(redis.hasKey(key("R0-2"))).isFalse();
		assertThat(holdRowsFor("alice")).isZero();
	}

	@Test
	void whenPostgresDisagreesTheRedisClaimIsRolledBack() {
		// Seat held in Postgres but with no Redis key, as after a Redis restart.
		optimistic.tryHold(eventId, "bob", List.of("R0-4"), TTL);

		HoldResult result = strategy.tryHold(eventId, "alice", List.of("R0-4", "R0-5"), TTL);

		assertThat(result).isEqualTo(new HoldResult.Conflict(List.of("R0-4")));
		assertThat(redis.hasKey(key("R0-4"))).isFalse();
		assertThat(redis.hasKey(key("R0-5"))).isFalse();
		assertThat(seatStatus("R0-5")).isEqualTo("AVAILABLE");
	}

	@Test
	void databaseErrorAlsoRollsBackTheRedisClaim() {
		strategy.tryHold(eventId, "alice", List.of("R0-1"), TTL);

		assertThatThrownBy(() -> strategy.tryHold(eventId, "alice", List.of("R0-2"), TTL))
				.isInstanceOf(ReservationException.class)
				.hasMessageContaining("active hold");
		assertThat(redis.hasKey(key("R0-2"))).isFalse();
	}

	@Test
	void releaseDeletesOnlyKeysStillOwnedByTheHold() {
		HoldResult.Held held = (HoldResult.Held) strategy.tryHold(eventId, "alice", List.of("R0-1", "R0-2"), TTL);
		// Pretend R0-2's key expired and another hold claimed it in the meantime.
		redis.opsForValue().set(key("R0-2"), "other-hold");

		strategy.seatsReleased(eventId, held.holdId(), List.of("R0-1", "R0-2"));

		assertThat(redis.hasKey(key("R0-1"))).isFalse();
		assertThat(redis.opsForValue().get(key("R0-2"))).isEqualTo("other-hold");
	}

	@Test
	void bookingMakesOwnKeysPermanentRecreatesMissingOnesAndLeavesOthersAlone() {
		HoldResult.Held held = (HoldResult.Held) strategy.tryHold(eventId, "alice", List.of("R0-1", "R0-2", "R0-3"), TTL);
		redis.delete(key("R0-2"));                            // expired while payment was in flight
		redis.opsForValue().set(key("R0-3"), "other-hold");   // and someone else's claim, which isn't ours to change

		strategy.seatsBooked(eventId, held.holdId(), List.of("R0-1", "R0-2", "R0-3"));

		assertThat(redis.opsForValue().get(key("R0-1"))).isEqualTo(held.holdId().toString());
		assertThat(redis.getExpire(key("R0-1"))).isEqualTo(-1L);   // -1: no TTL
		assertThat(redis.opsForValue().get(key("R0-2"))).isEqualTo(held.holdId().toString());
		assertThat(redis.getExpire(key("R0-2"))).isEqualTo(-1L);
		assertThat(redis.opsForValue().get(key("R0-3"))).isEqualTo("other-hold");

		// Cancelling the booking later deletes the keys through the normal release hook.
		strategy.seatsReleased(eventId, held.holdId(), List.of("R0-1", "R0-2"));
		assertThat(redis.hasKey(key("R0-1"))).isFalse();
		assertThat(redis.hasKey(key("R0-2"))).isFalse();
	}

	@Test
	void keysShareTheEventHashTagSoTheyMapToOneClusterSlot() {
		assertThat(RedisSeatHoldStrategy.keys(eventId, List.of("A-1", "B-2")))
				.containsExactly("seat:{" + eventId + "}:A-1", "seat:{" + eventId + "}:B-2");
	}

	@Test
	void whenRedisIsDownHoldsStillWorkThroughPostgres() {
		LettuceConnectionFactory deadFactory = new LettuceConnectionFactory(
				new RedisStandaloneConfiguration("localhost", 1),
				LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(500)).build());
		deadFactory.afterPropertiesSet();
		deadFactory.start();
		try {
			RedisSeatHoldStrategy withoutRedis = new RedisSeatHoldStrategy(new StringRedisTemplate(deadFactory), optimistic);

			assertThat(withoutRedis.tryHold(eventId, "alice", List.of("R0-3"), TTL)).isInstanceOf(HoldResult.Held.class);
			assertThat(withoutRedis.tryHold(eventId, "bob", List.of("R0-3"), TTL)).isInstanceOf(HoldResult.Conflict.class);
			assertThat(seatStatus("R0-3")).isEqualTo("HELD");
		} finally {
			deadFactory.destroy();
		}
	}

	private String key(String seatId) {
		return "seat:{" + eventId + "}:" + seatId;
	}

	private String seatStatus(String seatId) {
		return jdbc.queryForObject("SELECT status FROM event_seat WHERE event_id = ? AND seat_id = ?",
				String.class, eventId, seatId);
	}

	private int holdRowsFor(String userId) {
		return jdbc.queryForObject("SELECT count(*) FROM hold WHERE event_id = ? AND user_id = ?",
				Integer.class, eventId, userId);
	}
}
