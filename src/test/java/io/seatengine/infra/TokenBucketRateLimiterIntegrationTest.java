package io.seatengine.infra;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.infra.TokenBucketRateLimiter.Decision;
import io.seatengine.support.ConcurrentRunner.Outcome;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static io.seatengine.support.ConcurrentRunner.runConcurrently;
import static org.assertj.core.api.Assertions.assertThat;

/** The token bucket Lua script against real Redis. Each test uses its own bucket key. */
class TokenBucketRateLimiterIntegrationTest extends AbstractIntegrationTest {

	@Autowired
	private TokenBucketRateLimiter limiter;

	@Test
	void fullBucketAllowsTheBurstThenRefusesWithARetryAfter() {
		String key = newBucket();

		for (int i = 0; i < 5; i++) {
			assertThat(limiter.tryAcquire(key, 1, 5).allowed()).as("request %d", i + 1).isTrue();
		}
		Decision refused = limiter.tryAcquire(key, 1, 5);

		assertThat(refused.allowed()).isFalse();
		// At 1 token/second the next token is at most a second away.
		assertThat(refused.retryAfter()).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(1));
	}

	@Test
	void tokensComeBackAtTheConfiguredRate() throws InterruptedException {
		String key = newBucket();
		assertThat(limiter.tryAcquire(key, 20, 1).allowed()).isTrue();
		assertThat(limiter.tryAcquire(key, 20, 1).allowed()).isFalse();

		Thread.sleep(100);  // 20 tokens/second: one token every 50 ms

		assertThat(limiter.tryAcquire(key, 20, 1).allowed()).isTrue();
	}

	@Test
	void fiftyConcurrentRequestsOnABucketOfTen_exactlyTenAllowed() {
		String key = newBucket();

		// A refill rate this low adds no token during the test, so exactly the 10 in the bucket
		// can be handed out. If read-refill-take-write weren't atomic, some would be handed out twice.
		List<Outcome<Decision>> outcomes = runConcurrently(50, i -> limiter.tryAcquire(key, 0.001, 10));

		assertThat(outcomes).allSatisfy(o -> assertThat(o.error()).isNull());
		assertThat(outcomes).filteredOn(o -> o.value().allowed()).hasSize(10);
	}

	@Test
	void bucketsAreIndependent() {
		String alice = newBucket();
		String bob = newBucket();
		assertThat(limiter.tryAcquire(alice, 0.001, 1).allowed()).isTrue();
		assertThat(limiter.tryAcquire(alice, 0.001, 1).allowed()).isFalse();

		assertThat(limiter.tryAcquire(bob, 0.001, 1).allowed()).isTrue();
	}

	private static String newBucket() {
		return "ratelimit:test:" + UUID.randomUUID();
	}
}
