package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.api.EventController.EventResponse;
import io.seatengine.api.EventController.SeatMapResponse;
import io.seatengine.domain.EventStatus;
import io.seatengine.domain.SeatStatus;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class EventApiIntegrationTest extends AbstractIntegrationTest {

	@Test
	void createsEventWithOneAvailableSeatPerVenueSeat() {
		UUID venueId = createVenue(2, 5).id();

		EventResponse event = createEvent(venueId);

		assertThat(event.status()).isEqualTo(EventStatus.ON_SALE);
		assertThat(event.seats().total()).isEqualTo(10);
		assertThat(event.seats().available()).isEqualTo(10);
	}

	@Test
	void getEventReturnsDetailsAndLiveCounts() {
		EventResponse created = createEvent(createVenue(1, 4).id());
		// Simulate one booked and one held seat directly in the DB to check the counts query.
		jdbc.update("UPDATE event_seat SET status = 'BOOKED', booking_id = ? WHERE event_id = ? AND seat_id = 'R0-1'",
				UUID.randomUUID(), created.id());
		jdbc.update("UPDATE event_seat SET status = 'HELD', hold_id = ? WHERE event_id = ? AND seat_id = 'R0-2'",
				UUID.randomUUID(), created.id());

		client.get().uri("/api/v1/events/{id}", created.id())
				.exchange()
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.name").isEqualTo("Test event")
				.jsonPath("$.seats.available").isEqualTo(2)
				.jsonPath("$.seats.held").isEqualTo(1)
				.jsonPath("$.seats.booked").isEqualTo(1)
				.jsonPath("$.seats.total").isEqualTo(4);
	}

	@Test
	void seatMapListsEverySeatInOrderWithPriceAndStatus() {
		EventResponse event = createEvent(createVenue(2, 3).id());

		SeatMapResponse map = client.get().uri("/api/v1/events/{id}/seats", event.id())
				.exchange()
				.expectStatus().isOk()
				.expectBody(SeatMapResponse.class)
				.returnResult().getResponseBody();

		assertThat(map.seats()).extracting(s -> s.seatId())
				.containsExactly("R0-1", "R0-2", "R0-3", "R1-1", "R1-2", "R1-3");
		assertThat(map.seats()).allSatisfy(s -> {
			assertThat(s.status()).isEqualTo(SeatStatus.AVAILABLE);
			assertThat(s.priceCents()).isEqualTo(5000);
			assertThat(s.section()).isEqualTo("Main");
		});
	}

	@Test
	void unknownEventIsNotFoundProblem() {
		client.get().uri("/api/v1/events/{id}", UUID.randomUUID())
				.exchange()
				.expectStatus().isNotFound()
				.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
				.expectBody()
				.jsonPath("$.code").isEqualTo("EVENT_NOT_FOUND");

		client.get().uri("/api/v1/events/{id}/seats", UUID.randomUUID())
				.exchange()
				.expectStatus().isNotFound()
				.expectBody()
				.jsonPath("$.code").isEqualTo("EVENT_NOT_FOUND");
	}

	@Test
	void unknownVenueIsNotFoundProblem() {
		postEvent(UUID.randomUUID(), Map.of("Main", 100))
				.expectStatus().isNotFound()
				.expectBody()
				.jsonPath("$.code").isEqualTo("VENUE_NOT_FOUND");
	}

	@Test
	void everySectionNeedsAPriceAndNoExtraSectionsAllowed() {
		UUID venueId = createVenue(1, 1).id();

		postEvent(venueId, Map.of("Other", 100))
				.expectStatus().isBadRequest()
				.expectBody()
				.jsonPath("$.code").isEqualTo("MISSING_SECTION_PRICE");

		postEvent(venueId, Map.of("Main", 100, "Other", 100))
				.expectStatus().isBadRequest()
				.expectBody()
				.jsonPath("$.code").isEqualTo("UNKNOWN_SECTION");
	}

	@Test
	void negativePriceFailsValidation() {
		postEvent(createVenue(1, 1).id(), Map.of("Main", -1))
				.expectStatus().isBadRequest()
				.expectBody()
				.jsonPath("$.code").isEqualTo("VALIDATION_FAILED");
	}

	@Test
	void invalidUuidInPathIsBadRequestProblem() {
		client.get().uri("/api/v1/events/not-a-uuid")
				.exchange()
				.expectStatus().isBadRequest()
				.expectBody()
				.jsonPath("$.code").isEqualTo("BAD_REQUEST");
	}

	private RestTestClient.ResponseSpec postEvent(UUID venueId, Map<String, Integer> prices) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("venueId", venueId);
		body.put("name", "Event");
		body.put("startsAt", "2030-01-01T19:00:00Z");
		body.put("sectionPrices", prices);
		return client.post().uri("/api/v1/events")
				.contentType(MediaType.APPLICATION_JSON)
				.body(body)
				.exchange();
	}
}
