package io.seatengine.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * Settings under {@code reservation.*} in application.yml, validated at startup so a typo
 * fails fast instead of at the first request.
 *
 * @param strategy        which {@link io.seatengine.strategy.SeatHoldStrategy} handles holds:
 *                        naive, pessimistic, optimistic or redis
 * @param holdTtl         how long a hold lasts before it expires
 * @param maxSeatsPerHold most seats one hold may contain
 * @param lockTimeout     longest a pessimistic hold waits for a row lock before giving up
 *                        (Postgres {@code lock_timeout}), so blocked requests can't pile up
 */
@Validated
@ConfigurationProperties("reservation")
public record ReservationProperties(
		@NotBlank String strategy,
		@NotNull Duration holdTtl,
		@Min(1) @Max(100) int maxSeatsPerHold,
		@NotNull Duration lockTimeout) {
}
