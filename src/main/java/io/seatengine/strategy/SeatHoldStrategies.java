package io.seatengine.strategy;

import io.seatengine.config.ReservationProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * All strategy implementations, looked up by name. The one named by {@code reservation.strategy}
 * is the "active" one used by the API. Tests use {@link #get} to run the same concurrency suite
 * against every strategy inside one application context.
 */
@Component
public class SeatHoldStrategies {

	private static final Logger log = LoggerFactory.getLogger(SeatHoldStrategies.class);

	private final Map<String, SeatHoldStrategy> byName;
	private final SeatHoldStrategy active;

	public SeatHoldStrategies(List<SeatHoldStrategy> strategies, ReservationProperties properties) {
		this.byName = strategies.stream().collect(Collectors.toMap(SeatHoldStrategy::name, Function.identity()));
		this.active = get(properties.strategy());
		log.info("Active seat-hold strategy: {}", active.name());
	}

	/** The strategy selected by {@code reservation.strategy}. */
	public SeatHoldStrategy active() {
		return active;
	}

	/**
	 * Returns the strategy with this name.
	 *
	 * @throws IllegalArgumentException if no strategy has that name (fails application startup for a bad config value)
	 */
	public SeatHoldStrategy get(String name) {
		SeatHoldStrategy strategy = byName.get(name);
		if (strategy == null) {
			throw new IllegalArgumentException("unknown reservation.strategy '" + name + "', expected one of " + byName.keySet());
		}
		return strategy;
	}
}
