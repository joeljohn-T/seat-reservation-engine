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
 * @param idempotency     the Idempotency-Key handling of POST holds and POST confirm
 * @param rateLimit       the per-user token bucket in front of POST holds
 * @param seatMapCache    the Redis cache in front of GET seat map
 */
@Validated
@ConfigurationProperties("reservation")
public record ReservationProperties(
		@NotBlank String strategy,
		@NotNull Duration holdTtl,
		@Min(1) @Max(100) int maxSeatsPerHold,
		@NotNull Duration lockTimeout,
		@NotNull @Valid Payment payment,
		@NotNull @Valid Expiry expiry,
		@NotNull @Valid Idempotency idempotency,
		@NotNull @Valid RateLimit rateLimit,
		@NotNull @Valid SeatMapCache seatMapCache) {

	/**
	 * @param ttl how long a cached seat map is served before it is rebuilt from Postgres, which
	 *            is also the most out of date it can be
	 */
	public record SeatMapCache(@NotNull Duration ttl) {
	}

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

	/**
	 * @param keyTtl        how long a key and its stored response are kept; a retry after that runs again
	 * @param waitTimeout   how long a duplicate request waits for the first one to finish before it
	 *                      gets 409 IDEMPOTENCY_KEY_IN_PROGRESS
	 * @param abandonAfter  a key still without a response after this long is treated as abandoned
	 *                      (its request died, e.g. the instance crashed) and may be taken over.
	 *                      Must be far longer than any real request can take.
	 * @param purgeInterval how often expired keys are deleted
	 */
	public record Idempotency(
			@NotNull Duration keyTtl,
			@NotNull Duration waitTimeout,
			@NotNull Duration abandonAfter,
			@NotNull Duration purgeInterval) {
	}

	/**
	 * @param holdsPerSecond tokens added to each user's bucket per second: the sustained rate of
	 *                       hold requests one user may make
	 * @param holdBurst      bucket size: how many hold requests one user may make at once after
	 *                       being idle
	 */
	public record RateLimit(
			@DecimalMin("0.001") double holdsPerSecond,
			@Min(1) int holdBurst) {
	}
}
