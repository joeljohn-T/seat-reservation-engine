package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.api.VenueController.VenueResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class VenueApiIntegrationTest extends AbstractIntegrationTest {

	@Test
	void createsVenueWithAllSeatsOfTheLayout() {
		VenueResponse venue = createVenue(3, 10);

		assertThat(venue.seatCount()).isEqualTo(30);
		Integer stored = jdbc.queryForObject("SELECT count(*) FROM venue_seat WHERE venue_id = ?", Integer.class, venue.id());
		assertThat(stored).isEqualTo(30);
	}

	@Test
	void createsTenThousandSeatVenueInOneRequest() {
		VenueResponse venue = createVenue(100, 100);

		assertThat(venue.seatCount()).isEqualTo(10_000);
	}

	@Test
	void rejectsMissingFieldsWithValidationProblem() {
		client.post().uri("/api/v1/venues")
				.contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("name", ""))
				.exchange()
				.expectStatus().isBadRequest()
				.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
				.expectBody()
				.jsonPath("$.code").isEqualTo("VALIDATION_FAILED")
				.jsonPath("$.errors[*].field").value(fields -> assertThat((List<Object>) fields).contains("name", "layout"));
	}

	@Test
	void rejectsDuplicateRowLabelsAsInvalidLayout() {
		Map<String, Object> body = Map.of(
				"name", "Bad venue",
				"layout", Map.of("sections", List.of(
						Map.of("name", "Floor", "rows", List.of(Map.of("label", "A", "seats", 5))),
						Map.of("name", "Balcony", "rows", List.of(Map.of("label", "A", "seats", 5))))));

		client.post().uri("/api/v1/venues")
				.contentType(MediaType.APPLICATION_JSON)
				.body(body)
				.exchange()
				.expectStatus().isBadRequest()
				.expectBody()
				.jsonPath("$.code").isEqualTo("INVALID_LAYOUT");
	}

	@Test
	void rejectsMalformedJson() {
		client.post().uri("/api/v1/venues")
				.contentType(MediaType.APPLICATION_JSON)
				.body("{not json")
				.exchange()
				.expectStatus().isBadRequest()
				.expectBody()
				.jsonPath("$.code").isEqualTo("MALFORMED_REQUEST");
	}
}
