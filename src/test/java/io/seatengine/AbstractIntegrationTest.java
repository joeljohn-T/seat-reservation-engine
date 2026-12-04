package io.seatengine;

import io.seatengine.api.EventController.EventResponse;
import io.seatengine.api.VenueController.VenueResponse;
import org.springframework.beans.factory.annotation.Autowired;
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
 * <p>Tests don't clean the database between runs: each test creates its own venue and event
 * with fresh UUIDs, so tests can't see each other's data.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(TestcontainersConfiguration.class)
public abstract class AbstractIntegrationTest {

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

}
