package io.seatengine.api.error;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class ProblemDetailsHandlerTest {

	@Test
	void retryAfterRoundsUpToWholeSecondsAndIsNeverZero() {
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ZERO)).isEqualTo(1);
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofMillis(1))).isEqualTo(1);
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofMillis(1000))).isEqualTo(1);
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofMillis(1001))).isEqualTo(2);
		assertThat(ProblemDetailsHandler.retryAfterSeconds(Duration.ofSeconds(5))).isEqualTo(5);
	}
}
