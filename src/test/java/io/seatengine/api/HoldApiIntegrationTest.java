package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.api.HoldController.HoldResponse;
import io.seatengine.domain.HoldStatus;
import io.seatengine.support.InvariantChecker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class HoldApiIntegrationTest extends AbstractIntegrationTest {

	private UUID eventId;

	@BeforeEach
	void createEvent() {
		eventId = createEvent(createVenue(2, 10).id()).id();
	}

	@Test
	void holdsSeatsAndReturnsTheHold() {
		HoldResponse hold = postHold("alice", List.of("R0-2", "R0-1"))
				.expectStatus().isCreated()
				.expectHeader().exists("Location")
				.expectBody(HoldResponse.class)
				.returnResult().getResponseBody();

		assertThat(hold.status()).isEqualTo(HoldStatus.ACTIVE);
		assertThat(hold.seatIds()).containsExactly("R0-1", "R0-2");
		assertThat(hold.secondsRemaining()).isEqualTo(600);
		assertThat(seatStatus("R0-1")).isEqualTo("HELD");
	}

	@Test
	void secondUserGetsConflictListingOnlyTheTakenSeats() {
		postHold("alice", List.of("R0-1")).expectStatus().isCreated();

		postHold("bob", List.of("R0-1", "R0-2"))
				.expectStatus().isEqualTo(409)
				.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
				.expectBody()
				.jsonPath("$.code").isEqualTo("SEAT_UNAVAILABLE")
				.jsonPath("$.unavailableSeats").isEqualTo(List.of("R0-1"));

		// All-or-nothing: the free seat R0-2 was not held for bob either.
		assertThat(seatStatus("R0-2")).isEqualTo("AVAILABLE");
	}

	@Test
	void userCanHaveOnlyOneActiveHoldPerEvent() {
		postHold("alice", List.of("R0-1")).expectStatus().isCreated();

		postHold("alice", List.of("R0-5"))
				.expectStatus().isEqualTo(409)
				.expectBody().jsonPath("$.code").isEqualTo("ACTIVE_HOLD_EXISTS");
		assertThat(seatStatus("R0-5")).isEqualTo("AVAILABLE");
	}

	@Test
	void rejectsInvalidSelections() {
		postHold("alice", List.of("R0-1", "R0-2", "R0-3", "R0-4", "R0-5", "R0-6", "R0-7", "R0-8", "R0-9"))
				.expectStatus().isBadRequest()
				.expectBody().jsonPath("$.code").isEqualTo("TOO_MANY_SEATS");
		postHold("alice", List.of())
				.expectStatus().isBadRequest()
				.expectBody().jsonPath("$.code").isEqualTo("INVALID_SEAT_SELECTION");
		postHold("alice", List.of("R0-1", "Z-99"))
				.expectStatus().isBadRequest()
				.expectBody()
				.jsonPath("$.code").isEqualTo("UNKNOWN_SEATS")
				.jsonPath("$.unknownSeats").isEqualTo(List.of("Z-99"));
	}

	@Test
	void requiresUserIdHeader() {
		client.post().uri("/api/v1/events/{id}/holds", eventId)
				.header("Idempotency-Key", newKey())
				.contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("seatIds", List.of("R0-1")))
				.exchange()
				.expectStatus().isBadRequest()
				.expectBody().jsonPath("$.code").isEqualTo("MISSING_HEADER");
	}

	@Test
	void unknownEventAndEventNotOnSale() {
		client.post().uri("/api/v1/events/{id}/holds", UUID.randomUUID())
				.header("X-User-Id", "alice")
				.header("Idempotency-Key", newKey())
				.contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("seatIds", List.of("R0-1")))
				.exchange()
				.expectStatus().isNotFound()
				.expectBody().jsonPath("$.code").isEqualTo("EVENT_NOT_FOUND");

		UUID scheduled = createScheduledEvent();
		client.post().uri("/api/v1/events/{id}/holds", scheduled)
				.header("X-User-Id", "alice")
				.header("Idempotency-Key", newKey())
				.contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("seatIds", List.of("R0-1")))
				.exchange()
				.expectStatus().isEqualTo(409)
				.expectBody().jsonPath("$.code").isEqualTo("EVENT_NOT_ON_SALE");
	}

	@Test
	void ownerCanReadHoldOthersCannot() {
		UUID holdId = createHold("alice", "R1-1");

		client.get().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "alice")
				.exchange()
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.status").isEqualTo("ACTIVE")
				.jsonPath("$.seatIds").isEqualTo(List.of("R1-1"));
		client.get().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "mallory")
				.exchange()
				.expectStatus().isForbidden()
				.expectBody().jsonPath("$.code").isEqualTo("HOLD_NOT_OWNED");
		client.get().uri("/api/v1/holds/{id}", UUID.randomUUID()).header("X-User-Id", "alice")
				.exchange()
				.expectStatus().isNotFound()
				.expectBody().jsonPath("$.code").isEqualTo("HOLD_NOT_FOUND");
	}

	@Test
	void releaseFreesSeatsIsIdempotentAndLetsUserHoldAgain() {
		UUID holdId = createHold("alice", "R1-2");

		client.delete().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "mallory")
				.exchange()
				.expectStatus().isForbidden();
		client.delete().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "alice")
				.exchange()
				.expectStatus().isNoContent();
		client.delete().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "alice")
				.exchange()
				.expectStatus().isNoContent();

		assertThat(seatStatus("R1-2")).isEqualTo("AVAILABLE");
		client.get().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "alice")
				.exchange()
				.expectBody().jsonPath("$.status").isEqualTo("RELEASED").jsonPath("$.secondsRemaining").isEqualTo(0);
		postHold("bob", List.of("R1-2")).expectStatus().isCreated();
		postHold("alice", List.of("R1-3")).expectStatus().isCreated();
	}

	@Test
	void expiredButUnsweptHoldIsReportedAsExpired() {
		UUID holdId = createHold("alice", "R1-4");
		jdbc.update("UPDATE hold SET expires_at = now() - interval '1 second' WHERE id = ?", holdId);

		client.get().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "alice")
				.exchange()
				.expectBody()
				.jsonPath("$.status").isEqualTo("EXPIRED")
				.jsonPath("$.secondsRemaining").isEqualTo(0);
	}

	@Test
	void userWhoseOldHoldExpiredButIsUnsweptCanHoldAgainAtOnce() {
		UUID oldHold = createHold("erin", "R1-5");
		jdbc.update("UPDATE hold SET expires_at = now() - interval '1 second' WHERE id = ?", oldHold);

		createHold("erin", "R1-6");

		assertThat(holdStatus(oldHold)).isEqualTo("EXPIRED");
		assertThat(seatStatus("R1-5")).isEqualTo("AVAILABLE");
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	@Test
	void releasingAnExpiredButUnsweptHoldRecordsItAsExpired() {
		UUID holdId = createHold("frank", "R1-7");
		jdbc.update("UPDATE hold SET expires_at = now() - interval '1 second' WHERE id = ?", holdId);

		client.delete().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "frank")
				.exchange()
				.expectStatus().isNoContent();

		assertThat(holdStatus(holdId)).isEqualTo("EXPIRED");
		assertThat(seatStatus("R1-7")).isEqualTo("AVAILABLE");
	}

	private UUID createHold(String userId, String seatId) {
		return postHold(userId, List.of(seatId))
				.expectStatus().isCreated()
				.expectBody(HoldResponse.class)
				.returnResult().getResponseBody().id();
	}

	private RestTestClient.ResponseSpec postHold(String userId, List<String> seatIds) {
		return client.post().uri("/api/v1/events/{id}/holds", eventId)
				.header("X-User-Id", userId)
				.header("Idempotency-Key", newKey())
				.contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("seatIds", seatIds))
				.exchange();
	}

	private String seatStatus(String seatId) {
		return jdbc.queryForObject("SELECT status FROM event_seat WHERE event_id = ? AND seat_id = ?",
				String.class, eventId, seatId);
	}

	private UUID createScheduledEvent() {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("venueId", createVenue(1, 1).id());
		body.put("name", "Later");
		body.put("startsAt", "2030-01-01T19:00:00Z");
		body.put("status", "SCHEDULED");
		body.put("sectionPrices", Map.of("Main", 100));
		return client.post().uri("/api/v1/events")
				.contentType(MediaType.APPLICATION_JSON)
				.body(body)
				.exchange()
				.expectStatus().isCreated()
				.expectBody(EventController.EventResponse.class)
				.returnResult().getResponseBody().id();
	}
}
