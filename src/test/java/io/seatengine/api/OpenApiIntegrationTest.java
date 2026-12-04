package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;

import java.util.List;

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
	void idempotencyKeyHeaderIsDocumentedAsRequired() {
		client.get().uri("/v3/api-docs")
				.exchange()
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.paths['/api/v1/events/{eventId}/holds'].post.parameters[?(@.name == 'Idempotency-Key')].required")
				.isEqualTo(List.of(true))
				.jsonPath("$.paths['/api/v1/holds/{holdId}/confirm'].post.parameters[?(@.name == 'Idempotency-Key')].required")
				.isEqualTo(List.of(true));
	}

	@Test
	void swaggerUiIsServed() {
		client.get().uri("/swagger-ui/index.html")
				.exchange()
				.expectStatus().isOk();
	}
}
