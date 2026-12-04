package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;

class OpenApiIntegrationTest extends AbstractIntegrationTest {

	@Test
	void openApiDocumentListsTheEndpoints() {
		client.get().uri("/v3/api-docs")
				.exchange()
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.paths['/api/v1/venues']").exists()
				.jsonPath("$.paths['/api/v1/events/{eventId}/seats']").exists();
	}

	@Test
	void swaggerUiIsServed() {
		client.get().uri("/swagger-ui/index.html")
				.exchange()
				.expectStatus().isOk();
	}
}
