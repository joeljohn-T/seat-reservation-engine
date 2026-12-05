package io.seatengine.api;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.seatengine.AbstractIntegrationTest;
import io.seatengine.api.EventController.EventResponse;
import io.seatengine.strategy.SeatHoldStrategies;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The custom metrics move when the API does the matching thing, and Prometheus can scrape them.
 * Meters are shared by the whole test run, so every assertion compares before/after values.
 */
class MetricsIntegrationTest extends AbstractIntegrationTest {

	@Autowired
	private MeterRegistry registry;
	@Autowired
	private SeatHoldStrategies strategies;

	private String strategy;
	private UUID eventId;

	@BeforeEach
	void setUp() {
		strategy = strategies.active().name();
		EventResponse event = createEvent(createVenue(1, 4).id());
		eventId = event.id();
	}

	@Test
	void holdsConflictsBookingsAndExpiriesAreCounted() {
		double attempted = counter("holds.attempted", "strategy", strategy);
		double succeeded = counter("holds.succeeded", "strategy", strategy);
		double conflicted = counter("holds.conflicted", "strategy", strategy);
		double confirmed = counter("bookings.confirmed", "strategy", strategy);
		double expired = counter("holds.expired");
		long heldTimings = timerCount(strategy, "held");
		long conflictTimings = timerCount(strategy, "conflict");

		UUID aliceHold = holdSeats(eventId, "metrics-alice", "R0-1");
		client.post().uri("/api/v1/events/{id}/holds", eventId)
				.header("X-User-Id", "metrics-bob")
				.header("Idempotency-Key", newKey())
				.contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("seatIds", List.of("R0-1")))
				.exchange()
				.expectStatus().isEqualTo(409);
		confirm(aliceHold, "metrics-alice").expectStatus().isCreated();
		// Carol's hold runs out; her next hold expires it on the spot (lazy expiry).
		UUID carolHold = holdSeats(eventId, "metrics-carol", "R0-2");
		expireNow(carolHold);
		holdSeats(eventId, "metrics-carol", "R0-3");

		assertThat(counter("holds.attempted", "strategy", strategy) - attempted).isEqualTo(4);
		assertThat(counter("holds.succeeded", "strategy", strategy) - succeeded).isEqualTo(3);
		assertThat(counter("holds.conflicted", "strategy", strategy) - conflicted).isEqualTo(1);
		assertThat(counter("bookings.confirmed", "strategy", strategy) - confirmed).isEqualTo(1);
		assertThat(counter("holds.expired") - expired).isEqualTo(1);
		assertThat(timerCount(strategy, "held") - heldTimings).isEqualTo(3);
		assertThat(timerCount(strategy, "conflict") - conflictTimings).isEqualTo(1);
	}

	@Test
	void seatMapReadsAreCountedAsCacheHitsOrMisses() {
		double hits = counter("seatmap.cache.requests", "result", "hit");
		double misses = counter("seatmap.cache.requests", "result", "miss");

		for (int i = 0; i < 3; i++) {
			client.get().uri("/api/v1/events/{id}/seats", eventId).exchange().expectStatus().isOk();
		}

		double newHits = counter("seatmap.cache.requests", "result", "hit") - hits;
		double newMisses = counter("seatmap.cache.requests", "result", "miss") - misses;
		assertThat(newHits + newMisses).isEqualTo(3);
		assertThat(newMisses).as("the first read of a new event is a miss").isGreaterThanOrEqualTo(1);
	}

	@Test
	void prometheusEndpointExportsCustomPoolAndHttpMetrics() {
		holdSeats(eventId, "metrics-dave", "R0-4");

		String scrape = client.get().uri("/actuator/prometheus")
				.exchange()
				.expectStatus().isOk()
				.expectBody(String.class)
				.returnResult().getResponseBody();

		assertThat(scrape)
				.contains("holds_attempted_total{")
				.contains("hold_latency_seconds_bucket{")
				.contains("hikaricp_connections_active{")
				.contains("http_server_requests_seconds_bucket{");
	}

	private double counter(String name, String... tags) {
		Counter counter = registry.find(name).tags(tags).counter();
		return counter == null ? 0 : counter.count();
	}

	private long timerCount(String strategy, String outcome) {
		Timer timer = registry.find("hold.latency").tags("strategy", strategy, "outcome", outcome).timer();
		return timer == null ? 0 : timer.count();
	}
}
