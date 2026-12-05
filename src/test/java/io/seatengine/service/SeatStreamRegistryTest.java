package io.seatengine.service;

import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.ReservationException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SeatStreamRegistryTest {

	@Test
	void refusesStreamsOverTheCapWith503AndCountsThemCorrectly() {
		SeatStreamRegistry registry = new SeatStreamRegistry(JsonMapper.builder().build(), 2, Duration.ofMinutes(1));
		UUID eventId = UUID.randomUUID();

		registry.open(eventId);
		registry.open(UUID.randomUUID());
		assertThat(registry.openConnections()).isEqualTo(2);

		assertThatThrownBy(() -> registry.open(eventId))
				.isInstanceOfSatisfying(ReservationException.class, e -> {
					assertThat(e.code()).isEqualTo(ErrorCode.CONTENTION);
					assertThat(e.retryAfter()).isPositive();
				});
		assertThat(registry.openConnections()).isEqualTo(2);
	}
}
