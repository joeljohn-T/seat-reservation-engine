package io.seatengine.infra;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

/**
 * The application's own Micrometer metrics, in one place so their names and tags stay consistent.
 * Prometheus sees them as {@code holds_attempted_total}, {@code hold_latency_seconds_bucket} and
 * so on (Micrometer turns dots into underscores and adds the {@code _total} / unit suffixes).
 *
 * <p>Most meters carry a {@code strategy} tag so one Grafana panel can compare strategies.
 * Callers record a booking or an expiry only <b>after</b> its transaction has committed, so a
 * rolled-back change is never counted.
 *
 * <p>Thread-safe: Micrometer meters are safe to update from many threads at once, and
 * {@code registry.counter(...)} returns the already-registered meter for the same name and tags.
 */
@Component
public class ReservationMetrics {

	/** How a hold request ended, used as the {@code outcome} tag of {@code hold.latency}. */
	public enum HoldOutcome {
		/** The seats were held. */
		HELD,
		/** At least one seat was already taken: the expected loss in a race (409 SEAT_UNAVAILABLE). */
		CONFLICT,
		/** Refused by a business rule, e.g. ACTIVE_HOLD_EXISTS or UNKNOWN_SEATS. */
		REJECTED,
		/** Failed unexpectedly, e.g. lock timeout (503) or a database error (500). */
		ERROR
	}

	private final MeterRegistry registry;
	private final Counter holdsExpired;

	public ReservationMetrics(MeterRegistry registry) {
		this.registry = registry;
		// Registered up front (it has no tags to wait for), so dashboards show 0 rather than
		// "no data" before the first hold expires.
		this.holdsExpired = Counter.builder("holds.expired")
				.description("Holds marked EXPIRED, by the sweeper or lazily")
				.register(registry);
	}

	/** Starts timing a hold request; pass the result to {@link #holdFinished}. */
	public Timer.Sample startHold() {
		return Timer.start(registry);
	}

	/**
	 * Records one hold request: always {@code holds.attempted}, plus {@code holds.succeeded} or
	 * {@code holds.conflicted}, and its duration in the {@code hold.latency} timer. The timer
	 * publishes a histogram, so Prometheus can compute p50/p95/p99 across all instances.
	 */
	public void holdFinished(Timer.Sample sample, String strategy, HoldOutcome outcome) {
		registry.counter("holds.attempted", "strategy", strategy).increment();
		switch (outcome) {
			case HELD -> registry.counter("holds.succeeded", "strategy", strategy).increment();
			case CONFLICT -> registry.counter("holds.conflicted", "strategy", strategy).increment();
			case REJECTED, ERROR -> {
				// Counted as attempts only; the latency timer's outcome tag tells them apart.
			}
		}
		sample.stop(Timer.builder("hold.latency")
				.description("Time to answer a hold request, including the strategy's database and Redis work")
				.tag("strategy", strategy)
				.tag("outcome", outcome.name().toLowerCase())
				.publishPercentileHistogram()
				.register(registry));
	}

	/** A confirm has committed its booking. */
	public void bookingConfirmed(String strategy) {
		registry.counter("bookings.confirmed", "strategy", strategy).increment();
	}

	/** Holds were marked EXPIRED (by the sweeper or lazily) in a transaction that has committed. */
	public void holdsExpired(int count) {
		holdsExpired.increment(count);
	}

	/** One seat-map read, served from the cache ({@code hit}) or rebuilt from Postgres ({@code miss}). */
	public void seatMapCacheRead(boolean hit) {
		registry.counter("seatmap.cache.requests", "result", hit ? "hit" : "miss").increment();
	}
}
