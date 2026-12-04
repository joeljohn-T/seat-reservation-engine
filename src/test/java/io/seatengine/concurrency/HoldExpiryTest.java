package io.seatengine.concurrency;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.service.HoldExpiryService;
import io.seatengine.strategy.HoldResult;
import io.seatengine.strategy.SeatHoldStrategies;
import io.seatengine.strategy.SeatHoldStrategy;
import io.seatengine.support.ConcurrentRunner.Outcome;
import io.seatengine.support.InvariantChecker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.seatengine.support.ConcurrentRunner.runConcurrently;
import static org.assertj.core.api.Assertions.assertThat;

/** Holds really expire: the sweeper returns their seats, and confirming them is refused. */
class HoldExpiryTest extends AbstractIntegrationTest {

	@Autowired
	private SeatHoldStrategies strategies;

	@Autowired
	private HoldExpiryService expiry;

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {"pessimistic", "optimistic", "redis"})
	void twoSecondHoldsExpire_seatsComeBack_confirmIsGone(String strategyName) throws InterruptedException {
		SeatHoldStrategy strategy = strategies.get(strategyName);
		UUID eventId = createEvent(createVenue(1, 4).id()).id();
		List<HoldResult.Held> held = new ArrayList<>();
		for (int i = 1; i <= 4; i++) {
			held.add((HoldResult.Held) strategy.tryHold(eventId, "exp-" + strategyName + "-" + i, List.of("R0-" + i),
					Duration.ofSeconds(2)));
		}
		assertThat(seatStatus(eventId, "R0-1")).isEqualTo("HELD");

		waitUntilDatabaseTimeReaches(held.stream().map(HoldResult.Held::expiresAt).max(Instant::compareTo).orElseThrow());
		assertThat(expiry.sweep()).isGreaterThanOrEqualTo(4);

		for (int i = 1; i <= 4; i++) {
			assertThat(holdStatus(held.get(i - 1).holdId())).isEqualTo("EXPIRED");
			assertThat(seatStatus(eventId, "R0-" + i)).isEqualTo("AVAILABLE");
		}
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
		confirm(held.getFirst().holdId(), "exp-" + strategyName + "-1")
				.expectStatus().isEqualTo(410)
				.expectBody().jsonPath("$.code").isEqualTo("HOLD_EXPIRED");
		// The seat can be held again, by anyone (Redis keys expired with the same TTL).
		assertThat(strategy.tryHold(eventId, "exp-" + strategyName + "-next", List.of("R0-1"), Duration.ofMinutes(10)))
				.isInstanceOf(HoldResult.Held.class);
	}

	/**
	 * Four sweepers run at once over 60 expired holds (several batches each, batch size 25 in
	 * tests). FOR UPDATE SKIP LOCKED gives each sweeper different holds, so together they
	 * expire every hold exactly once and none of them waits for another.
	 */
	@Test
	void concurrentSweepersExpireEveryHoldExactlyOnce() {
		SeatHoldStrategy strategy = strategies.get("optimistic");
		UUID eventId = createEvent(createVenue(3, 20).id()).id();
		for (int row = 0; row < 3; row++) {
			for (int seat = 1; seat <= 20; seat++) {
				strategy.tryHold(eventId, "sweep-" + row + "-" + seat, List.of("R" + row + "-" + seat), Duration.ofMinutes(10));
			}
		}
		jdbc.update("UPDATE hold SET expires_at = now() - interval '1 second' WHERE event_id = ?", eventId);
		int expiredBefore = countExpiredHolds();

		List<Outcome<Integer>> outcomes = runConcurrently(4, i -> expiry.sweep());

		assertThat(outcomes).allSatisfy(o -> assertThat(o.error()).isNull());
		int expiredBySweepers = outcomes.stream().mapToInt(Outcome::value).sum();
		// Each hold counted by exactly one sweeper: the reported total equals the real change.
		assertThat(expiredBySweepers).isEqualTo(countExpiredHolds() - expiredBefore).isGreaterThanOrEqualTo(60);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM hold WHERE event_id = ? AND status = 'EXPIRED'",
				Integer.class, eventId)).isEqualTo(60);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM event_seat WHERE event_id = ? AND status = 'AVAILABLE'",
				Integer.class, eventId)).isEqualTo(60);
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	private int countExpiredHolds() {
		return jdbc.queryForObject("SELECT count(*) FROM hold WHERE status = 'EXPIRED'", Integer.class);
	}

	/** Polls the database clock (the clock expiry is measured against) until it reaches {@code instant}. */
	private void waitUntilDatabaseTimeReaches(Instant instant) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
		while (!jdbc.queryForObject("SELECT now() >= ?", Boolean.class, Timestamp.from(instant))) {
			if (System.nanoTime() > deadline) {
				throw new IllegalStateException("database time never reached " + instant);
			}
			Thread.sleep(100);
		}
	}
}
