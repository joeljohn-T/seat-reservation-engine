package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.api.DemoController.DemoInfo;
import io.seatengine.service.DemoRaceService.RaceResult;
import io.seatengine.service.DemoService;
import io.seatengine.service.DemoService.ResetResult;
import io.seatengine.support.InvariantChecker;
import io.seatengine.support.SseTestClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The demo event, the race button and the admin reset. These tests share the one demo event,
 * so each starts from a reset.
 */
class DemoApiIntegrationTest extends AbstractIntegrationTest {

	@LocalServerPort
	private int port;

	@Autowired
	private DemoService demoService;

	private UUID demoEvent;

	@BeforeEach
	void resetDemo() {
		demoEvent = demoService.demoEventId();
		demoService.reset();
	}

	@Test
	void demoInfoDescribesTheSeededEvent() {
		DemoInfo info = client.get().uri("/api/v1/demo").exchange()
				.expectStatus().isOk()
				.expectBody(DemoInfo.class).returnResult().getResponseBody();

		assertThat(info.eventId()).isEqualTo(demoEvent);
		assertThat(info.eventName()).isEqualTo("Live demo");
		assertThat(info.strategy()).isEqualTo("optimistic");
		assertThat(info.holdTtlSeconds()).isEqualTo(600);
		assertThat(info.raceSize()).isEqualTo(50);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM event_seat WHERE event_id = ?", Integer.class, demoEvent))
				.isEqualTo(120);
	}

	@Test
	void seedingFromManyThreadsAtOnceStillCreatesOneDemoEvent() throws Exception {
		List<Callable<UUID>> seeders = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			seeders.add(demoService::ensureDemoEvent);
		}
		Set<UUID> ids;
		try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
			List<UUID> results = new ArrayList<>();
			for (Future<UUID> f : threads.invokeAll(seeders)) {
				results.add(f.get());
			}
			ids = results.stream().collect(Collectors.toSet());
		}
		assertThat(ids).containsExactly(demoEvent);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM event WHERE name = 'Live demo'", Integer.class)).isEqualTo(1);
	}

	@Test
	void raceHasExactlyOneWinnerAndIsRateLimitedPerIp() {
		RaceResult result = race().expectStatus().isOk()
				.expectBody(RaceResult.class).returnResult().getResponseBody();

		assertThat(result.requests()).isEqualTo(50);
		assertThat(result.succeeded()).isEqualTo(1);
		assertThat(result.conflicts()).isEqualTo(49);
		assertThat(result.otherErrors()).isEmpty();
		assertThat(result.winner()).startsWith("race-");
		assertThat(seatStatus(demoEvent, result.seatId())).isEqualTo("HELD");
		assertThat(result.latencyMs().min()).isLessThanOrEqualTo(result.latencyMs().max());
		assertThat(InvariantChecker.violations(jdbc, demoEvent)).isEmpty();

		// The bucket holds 2 races per IP and refills one every 10 s: the third in a row is refused.
		race().expectStatus().isOk();
		race().expectStatus().isEqualTo(429)
				.expectHeader().exists("Retry-After")
				.expectBody().jsonPath("$.code").isEqualTo("RATE_LIMITED");
	}

	@Test
	void resetNeedsTheAdminToken() {
		client.post().uri("/api/v1/admin/demo/reset").exchange()
				.expectStatus().isUnauthorized()
				.expectBody().jsonPath("$.code").isEqualTo("ADMIN_TOKEN_INVALID");
		client.post().uri("/api/v1/admin/demo/reset").header("X-Admin-Token", "wrong").exchange()
				.expectStatus().isUnauthorized();
	}

	@Test
	void resetFreesEverySeatReleasesHoldsCancelsBookingsAndTellsStreams() throws Exception {
		UUID held = holdSeats(demoEvent, "dana", "A-1", "A-2");
		UUID toBook = holdSeats(demoEvent, "erin", "D-5");
		confirm(toBook, "erin").expectStatus().isCreated();

		try (SseTestClient stream = SseTestClient.connect(port, demoEvent)) {
			ResetResult result = client.post().uri("/api/v1/admin/demo/reset").header("X-Admin-Token", ADMIN_TOKEN)
					.exchange().expectStatus().isOk()
					.expectBody(ResetResult.class).returnResult().getResponseBody();

			assertThat(result.holdsReleased()).isEqualTo(1);
			assertThat(result.bookingsCancelled()).isEqualTo(1);
			assertThat(result.seatsFreed()).isEqualTo(3);
			stream.await("reset", data -> true, Duration.ofSeconds(10));
		}
		assertThat(holdStatus(held)).isEqualTo("RELEASED");
		assertThat(jdbc.queryForObject("SELECT status FROM booking WHERE hold_id = ?", String.class, toBook))
				.isEqualTo("CANCELLED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM event_seat WHERE event_id = ? AND status <> 'AVAILABLE'",
				Integer.class, demoEvent)).isZero();
		assertThat(InvariantChecker.violations(jdbc, demoEvent)).isEmpty();

		// The same seats can be held again straight away.
		holdSeats(demoEvent, "frank", "A-1", "D-5");
	}

	private RestTestClient.ResponseSpec race() {
		return client.post().uri("/api/v1/demo/race").exchange();
	}
}
