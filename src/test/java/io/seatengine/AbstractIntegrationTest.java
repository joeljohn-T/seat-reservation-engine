package io.seatengine;

import io.seatengine.api.EventController.EventResponse;
import io.seatengine.api.HoldController.HoldResponse;
import io.seatengine.api.VenueController.VenueResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Base class for integration tests: boots the whole app on a random port against
 * Testcontainers Postgres and Redis.
 *
 * <p>Every subclass shares the same annotations, so Spring's test-context cache reuses one
 * application context, and therefore one pair of containers, for the whole test run.
 * Adding per-class configuration (for example {@code @MockitoBean}) would create a new context
 * and new containers, so keep that to a minimum.
 *
 * <p>The scheduled expiry sweeper is off: tests call {@code HoldExpiryService.sweep()} when they
 * want a sweep, so a background run can't change a hold in the middle of a test. The sweep batch
 * size is small (25) so tests with a few dozen holds go through several batches. Payments go
 * through {@link io.seatengine.support.ScriptedPaymentGateway}.
 *
 * <p>The per-user rate limit is set very high here, because tests reuse user ids and send
 * requests much faster than 5 per second. {@code RateLimitApiIntegrationTest} is the one class
 * that needs the real limit; it runs in its own context. The idempotency wait timeout is short
 * (3s) so the test for it doesn't take long.
 *
 * <p>Hikari's connection timeout is the default 30s instead of the app's 3s: the concurrency tests
 * release 500 threads at once against a 16-connection pool and check correctness (exactly one
 * winner), not load shedding, so a slow CI machine must not turn waits into 503s.
 *
 * <p>{@code @AutoConfigureMetrics} keeps the Prometheus registry and endpoint that Spring Boot
 * otherwise replaces with a plain in-memory registry in tests, so the metrics tests see the
 * same meters production exports.
 *
 * <p>The demo is on, as in production: the startup seeder creates the demo event, and the admin
 * reset endpoint accepts {@link #ADMIN_TOKEN}. Only {@code DemoApiIntegrationTest} uses that event.
 *
 * <p>Tests don't clean the database between runs: each test creates its own venue and event
 * with fresh UUIDs, so tests can't see each other's data.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = {"reservation.expiry.sweeper-enabled=false", "reservation.expiry.batch-size=25",
				"reservation.rate-limit.holds-per-second=1000", "reservation.rate-limit.hold-burst=1000",
				"reservation.idempotency.wait-timeout=3s", "spring.datasource.hikari.connection-timeout=30000",
				"reservation.demo.admin-token=" + AbstractIntegrationTest.ADMIN_TOKEN})
@AutoConfigureRestTestClient
@AutoConfigureMetrics
@Import({TestcontainersConfiguration.class, TestPaymentConfiguration.class})
public abstract class AbstractIntegrationTest {

	/** The admin token configured for tests. */
	protected static final String ADMIN_TOKEN = "test-admin-token";

	@Autowired
	protected RestTestClient client;

	@Autowired
	protected JdbcTemplate jdbc;

	/** Creates a single-section venue ("Main") with the given number of rows and seats per row. */
	protected VenueResponse createVenue(int rows, int seatsPerRow) {
		List<Map<String, Object>> rowList = new ArrayList<>();
		for (int r = 0; r < rows; r++) {
			rowList.add(Map.of("label", "R" + r, "seats", seatsPerRow));
		}
		Map<String, Object> body = Map.of(
				"name", "Test venue",
				"layout", Map.of("sections", List.of(Map.of("name", "Main", "rows", rowList))));
		return client.post().uri("/api/v1/venues")
				.contentType(MediaType.APPLICATION_JSON)
				.body(body)
				.exchange()
				.expectStatus().isCreated()
				.expectBody(VenueResponse.class)
				.returnResult().getResponseBody();
	}

	/** Creates an ON_SALE event for a venue made by {@link #createVenue}, every seat priced at 5000 cents. */
	protected EventResponse createEvent(UUID venueId) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("venueId", venueId);
		body.put("name", "Test event");
		body.put("startsAt", "2030-01-01T19:00:00Z");
		body.put("sectionPrices", Map.of("Main", 5000));
		return client.post().uri("/api/v1/events")
				.contentType(MediaType.APPLICATION_JSON)
				.body(body)
				.exchange()
				.expectStatus().isCreated()
				.expectBody(EventResponse.class)
				.returnResult().getResponseBody();
	}

	/** A fresh Idempotency-Key, i.e. a new attempt rather than a retry. */
	protected static String newKey() {
		return UUID.randomUUID().toString();
	}

	/** Holds seats through the API (with a fresh Idempotency-Key) and returns the new hold's id. */
	protected UUID holdSeats(UUID eventId, String userId, String... seatIds) {
		return client.post().uri("/api/v1/events/{id}/holds", eventId)
				.header("X-User-Id", userId)
				.header("Idempotency-Key", newKey())
				.contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("seatIds", List.of(seatIds)))
				.exchange()
				.expectStatus().isCreated()
				.expectBody(HoldResponse.class)
				.returnResult().getResponseBody().id();
	}

	/** Calls the confirm endpoint with a fresh Idempotency-Key; the caller checks the response. */
	protected RestTestClient.ResponseSpec confirm(UUID holdId, String userId) {
		return confirm(holdId, userId, newKey());
	}

	/** Calls the confirm endpoint with the given Idempotency-Key; the caller checks the response. */
	protected RestTestClient.ResponseSpec confirm(UUID holdId, String userId, String idempotencyKey) {
		return client.post().uri("/api/v1/holds/{id}/confirm", holdId)
				.header("X-User-Id", userId)
				.header("Idempotency-Key", idempotencyKey)
				.exchange();
	}

	protected String seatStatus(UUID eventId, String seatId) {
		return jdbc.queryForObject("SELECT status FROM event_seat WHERE event_id = ? AND seat_id = ?",
				String.class, eventId, seatId);
	}

	protected String holdStatus(UUID holdId) {
		return jdbc.queryForObject("SELECT status FROM hold WHERE id = ?", String.class, holdId);
	}

	protected int bookingCount(UUID holdId) {
		return jdbc.queryForObject("SELECT count(*) FROM booking WHERE hold_id = ?", Integer.class, holdId);
	}

	/** Moves a hold's expiry into the past, as if its time had run out, without waiting. */
	protected void expireNow(UUID holdId) {
		jdbc.update("UPDATE hold SET expires_at = now() - interval '1 second' WHERE id = ?", holdId);
	}
}
