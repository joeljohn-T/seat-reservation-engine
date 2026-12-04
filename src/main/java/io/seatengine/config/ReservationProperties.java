package io.seatengine.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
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
 * @param payment         behaviour of the mock payment gateway
 * @param expiry          the background sweeper that expires holds
 */
@Validated
@ConfigurationProperties("reservation")
public record ReservationProperties(
		@NotBlank String strategy,
		@NotNull Duration holdTtl,
		@Min(1) @Max(100) int maxSeatsPerHold,
		@NotNull Duration lockTimeout,
		@NotNull @Valid Payment payment,
		@NotNull @Valid Expiry expiry) {

	/**
	 * @param latency     how long each simulated charge takes
	 * @param failureRate share of charges that are declined, from 0.0 (never) to 1.0 (always)
	 */
	public record Payment(
			@NotNull Duration latency,
			@DecimalMin("0.0") @DecimalMax("1.0") double failureRate) {
	}

	/**
	 * @param sweeperEnabled whether the scheduled sweeper runs (tests turn it off and call it directly)
	 * @param sweepInterval  pause between the end of one sweep and the start of the next
	 * @param batchSize      most holds expired in one transaction; a sweep keeps going until a batch is not full
	 */
	public record Expiry(
			boolean sweeperEnabled,
			@NotNull Duration sweepInterval,
			@Min(1) @Max(10_000) int batchSize) {
	}
}
