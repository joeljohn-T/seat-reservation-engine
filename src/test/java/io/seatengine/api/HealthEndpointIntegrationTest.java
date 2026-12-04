package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;

class HealthEndpointIntegrationTest extends AbstractIntegrationTest {

	@Test
	void healthIsUpWithDatabaseAndRedisReachable() {
		client.get().uri("/actuator/health")
				.exchange()
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.status").isEqualTo("UP")
				.jsonPath("$.components.db.status").isEqualTo("UP")
				.jsonPath("$.components.redis.status").isEqualTo("UP");
	}

}
