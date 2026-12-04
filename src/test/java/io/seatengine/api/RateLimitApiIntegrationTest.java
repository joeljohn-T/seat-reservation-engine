package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.support.ApiReply;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The per-user rate limit on POST holds, end to end. The other integration tests run with a
 * very high limit, so this class sets a real one (bursts of 2, then 1 per second) and therefore
 * gets its own Spring context and containers.
 */
@TestPropertySource(properties = {"reservation.rate-limit.holds-per-second=1", "reservation.rate-limit.hold-burst=2"})
class RateLimitApiIntegrationTest extends AbstractIntegrationTest {

	private UUID eventId;

	@BeforeEach
	void setUp() {
		eventId = createEvent(createVenue(1, 10).id()).id();
	}

	@Test
	void thirdHoldRequestInABurstOfTwoIs429WithRetryAfter() {
		String user = "rl-" + eventId;
		ApiReply first = ApiReply.of(postHold(user, newKey(), "R0-1"));
		ApiReply second = ApiReply.of(postHold(user, newKey(), "R0-2"));

		ApiReply third = ApiReply.of(postHold(user, newKey(), "R0-3"));

		assertThat(first.status()).isEqualTo(201);
		assertThat(second.code()).as("limited by the one-hold rule, not the rate").isEqualTo("ACTIVE_HOLD_EXISTS");
		assertThat(third.status()).isEqualTo(429);
		assertThat(third.contentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		assertThat(third.code()).isEqualTo("RATE_LIMITED");
		assertThat(third.retryAfter()).isEqualTo("1");
		assertThat(seatStatus(eventId, "R0-3")).isEqualTo("AVAILABLE");
	}

	@Test
	void eachUserHasTheirOwnBucketAndOtherEndpointsAreNotLimited() {
		String busy = "rl-busy-" + eventId;
		UUID holdId = UUID.fromString(ApiReply.of(postHold(busy, newKey(), "R0-4")).id());
		postHold(busy, newKey(), "R0-5");
		assertThat(ApiReply.of(postHold(busy, newKey(), "R0-5")).status()).isEqualTo(429);

		assertThat(ApiReply.of(postHold("rl-calm-" + eventId, newKey(), "R0-6")).status()).isEqualTo(201);
		for (int i = 0; i < 3; i++) {
			client.get().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", busy)
					.exchange().expectStatus().isOk();
		}
		confirm(holdId, busy).expectStatus().isCreated();
	}

	@Test
	void a429DoesNotUseUpTheIdempotencyKey() throws InterruptedException {
		String user = "rl-retry-" + eventId;
		UUID firstHold = UUID.fromString(ApiReply.of(postHold(user, newKey(), "R0-7")).id());
		client.delete().uri("/api/v1/holds/{id}", firstHold).header("X-User-Id", user)
				.exchange().expectStatus().isNoContent();
		ApiReply secondRequest = ApiReply.of(postHold(user, newKey(), "R0-8"));
		assertThat(secondRequest.status()).isEqualTo(201);
		String key = newKey();
		ApiReply limited = ApiReply.of(postHold(user, key, "R0-9"));
		assertThat(limited.status()).isEqualTo(429);
		client.delete().uri("/api/v1/holds/{id}", UUID.fromString(secondRequest.id())).header("X-User-Id", user)
				.exchange().expectStatus().isNoContent();

		Thread.sleep(Long.parseLong(limited.retryAfter()) * 1000 + 100);
		ApiReply retry = ApiReply.of(postHold(user, key, "R0-9"));

		assertThat(retry.status()).isEqualTo(201);
		assertThat(retry.replayed()).isFalse();
	}

	private RestTestClient.ResponseSpec postHold(String userId, String key, String seatId) {
		return client.post().uri("/api/v1/events/{id}/holds", eventId)
				.header("X-User-Id", userId)
				.header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON)
				.body(Map.of("seatIds", List.of(seatId)))
				.exchange();
	}
}
