package io.seatengine.concurrency;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.strategy.HoldResult;
import io.seatengine.strategy.SeatHoldStrategies;
import io.seatengine.strategy.SeatHoldStrategy;
import io.seatengine.support.ConcurrentRunner.Outcome;
import io.seatengine.support.InvariantChecker;
import org.junit.jupiter.params.ParameterizedTest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static io.seatengine.support.ConcurrentRunner.runConcurrently;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The concurrency suite every correct strategy must pass. Each test runs once per strategy
 * named in {@code @ValueSource}.
 */
class SeatHoldConcurrencyTest extends AbstractIntegrationTest {

	private static final Logger log = LoggerFactory.getLogger(SeatHoldConcurrencyTest.class);

	private static final Duration TTL = Duration.ofMinutes(10);

	@Autowired
	private SeatHoldStrategies strategies;

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {"pessimistic", "optimistic", "redis"})
	void fiveHundredUsersRaceForOneSeat_exactlyOneWins(String strategyName) {
		SeatHoldStrategy strategy = strategies.get(strategyName);
		UUID eventId = createEvent(createVenue(1, 1).id()).id();

		List<Outcome<HoldResult>> outcomes = runConcurrently(500,
				i -> strategy.tryHold(eventId, "user-" + i, List.of("R0-1"), TTL));

		assertThat(outcomes).allSatisfy(o -> assertThat(o.error()).isNull());
		List<HoldResult.Held> winners = held(outcomes);
		assertThat(winners).hasSize(1);
		assertThat(outcomes).filteredOn(o -> o.value() instanceof HoldResult.Conflict).hasSize(499);

		UUID seatHolder = jdbc.queryForObject(
				"SELECT hold_id FROM event_seat WHERE event_id = ? AND seat_id = 'R0-1'", UUID.class, eventId);
		assertThat(seatHolder).isEqualTo(winners.getFirst().holdId());
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	@ParameterizedTest(name = "{0}")
	@ValueSource(strings = {"pessimistic", "optimistic", "redis"})
	void twoHundredUsersGrabOverlappingGroups_invariantHolds(String strategyName) {
		SeatHoldStrategy strategy = strategies.get(strategyName);
		UUID eventId = createEvent(createVenue(5, 10).id()).id();  // 50 seats: R0-1 .. R4-10
		List<List<String>> requests = randomOverlappingGroups(200, 50, new Random(42));

		List<Outcome<HoldResult>> outcomes = runConcurrently(200,
				i -> strategy.tryHold(eventId, "user-" + i, requests.get(i), TTL));

		// A request may lose a lock race and be rolled back (deadlock victim / lock timeout).
		// That is a safe failure; anything else is a bug.
		assertThat(outcomes).allSatisfy(o -> {
			if (o.error() != null) {
				assertThat(o.error()).isInstanceOf(PessimisticLockingFailureException.class);
			}
		});
		List<HoldResult.Held> winners = held(outcomes);
		assertThat(winners).isNotEmpty();

		// Every seat held exactly once, by the hold that won it, and nothing else HELD.
		int seatsWon = 0;
		for (int i = 0; i < outcomes.size(); i++) {
			if (outcomes.get(i).value() instanceof HoldResult.Held h) {
				seatsWon += requests.get(i).size();
				Integer ownedByWinner = jdbc.queryForObject(
						"SELECT count(*) FROM event_seat WHERE event_id = ? AND hold_id = ? AND status = 'HELD'",
						Integer.class, eventId, h.holdId());
				assertThat(ownedByWinner).isEqualTo(requests.get(i).size());
			}
		}
		Integer heldSeats = jdbc.queryForObject(
				"SELECT count(*) FROM event_seat WHERE event_id = ? AND status = 'HELD'", Integer.class, eventId);
		assertThat(heldSeats).isEqualTo(seatsWon);
		log.info("{}: {} holds won ({} seats), {} conflicts, {} lock failures", strategyName, winners.size(), seatsWon,
				outcomes.stream().filter(o -> o.value() instanceof HoldResult.Conflict).count(),
				outcomes.stream().filter(o -> o.error() != null).count());
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	/** {@code count} random groups of 2-4 distinct seats from a 5x10 venue, sorted like the API does. */
	static List<List<String>> randomOverlappingGroups(int count, int seatCount, Random random) {
		List<String> allSeats = new ArrayList<>();
		for (int i = 0; i < seatCount; i++) {
			allSeats.add("R" + (i / 10) + "-" + (i % 10 + 1));
		}
		List<List<String>> groups = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			List<String> shuffled = new ArrayList<>(allSeats);
			Collections.shuffle(shuffled, random);
			groups.add(shuffled.subList(0, 2 + random.nextInt(3)).stream().sorted().toList());
		}
		return groups;
	}

	static List<HoldResult.Held> held(List<Outcome<HoldResult>> outcomes) {
		return outcomes.stream()
				.filter(o -> o.value() instanceof HoldResult.Held)
				.map(o -> (HoldResult.Held) o.value())
				.toList();
	}
}
