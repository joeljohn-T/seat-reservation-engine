package io.seatengine.concurrency;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.strategy.HoldResult;
import io.seatengine.strategy.SeatHoldStrategies;
import io.seatengine.support.ConcurrentRunner.Outcome;
import io.seatengine.support.InvariantChecker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static io.seatengine.support.ConcurrentRunner.runConcurrently;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * DEMONSTRATION, NOT A CORRECTNESS TEST. It proves the naive strategy is broken: it passes
 * only because the race really happens. It runs with the "naive" profile, in the throwaway
 * schema without the booking_seat unique index.
 */
@ActiveProfiles("naive")
@DisplayName("DEMONSTRATION: naive check-then-act double-holds seats under load")
class NaiveDoubleBookingDemoTest extends AbstractIntegrationTest {

	private static final Logger log = LoggerFactory.getLogger(NaiveDoubleBookingDemoTest.class);

	@Autowired
	private SeatHoldStrategies strategies;

	@Test
	void naiveProfileUsesSchemaWithoutTheDoubleBookingGuard() {
		assertThat(strategies.active().name()).isEqualTo("naive");
		assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo("naive");
		Integer guardIndexes = jdbc.queryForObject(
				"SELECT count(*) FROM pg_indexes WHERE schemaname = 'naive' AND indexname = 'booking_seat_one_confirmed_per_seat'",
				Integer.class);
		assertThat(guardIndexes).isZero();
	}

	/**
	 * No artificial sleep widens the race window: the race is real but timing-dependent. In
	 * practice nearly every run shows it (typically as many winners as there are pooled
	 * connections), but a single run can occasionally end with one winner, so the race is
	 * attempted on a fresh event up to 3 times.
	 */
	@Test
	void fiveHundredUsersRaceForOneSeat_severalWin() {
		long winners = 0;
		List<InvariantChecker.Violation> violations = List.of();
		for (int attempt = 1; attempt <= 3 && winners <= 1; attempt++) {
			UUID eventId = createEvent(createVenue(1, 1).id()).id();
			List<Outcome<HoldResult>> outcomes = runConcurrently(500,
					i -> strategies.active().tryHold(eventId, "user-" + i, List.of("R0-1"), Duration.ofMinutes(10)));
			winners = outcomes.stream().filter(o -> o.value() instanceof HoldResult.Held).count();
			violations = InvariantChecker.violations(jdbc, eventId);
			log.info("naive attempt {}: {} of 500 users were told they hold the only seat", attempt, winners);
		}

		// The bug, made visible: more than one user was told "the seat is yours".
		assertThat(winners).as("users who were told they hold the only seat").isGreaterThan(1);
		assertThat(violations).extracting(InvariantChecker.Violation::violation).contains("DOUBLE_HOLD");
	}
}
