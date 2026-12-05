package io.seatengine.api;

import io.seatengine.config.ReservationProperties;
import io.seatengine.service.DemoRaceService;
import io.seatengine.service.DemoRaceService.RaceResult;
import io.seatengine.service.DemoService;
import io.seatengine.strategy.SeatHoldStrategies;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** What the demo page at "/" needs: which event to show, and the race button. */
@RestController
@RequestMapping("/api/v1/demo")
public class DemoController {

	/** Everything the page needs to start: the event, the strategy, and the limits it shows. */
	public record DemoInfo(UUID eventId, String eventName, String strategy, long holdTtlSeconds, int maxSeatsPerHold,
			int raceSize) {
	}

	private final DemoService demo;
	private final DemoRaceService race;
	private final SeatHoldStrategies strategies;
	private final ReservationProperties properties;

	public DemoController(DemoService demo, DemoRaceService race, SeatHoldStrategies strategies,
			ReservationProperties properties) {
		this.demo = demo;
		this.race = race;
		this.strategies = strategies;
		this.properties = properties;
	}

	/** 404 DEMO_NOT_AVAILABLE if the demo is off. */
	@GetMapping
	public DemoInfo info() {
		return new DemoInfo(demo.demoEventId(), properties.demo().eventName(), strategies.active().name(),
				properties.holdTtl().toSeconds(), properties.maxSeatsPerHold(), properties.demo().raceSize());
	}

	/**
	 * Sends {@code reservation.demo.race-size} simultaneous hold requests for one random free seat,
	 * each from a different user, and reports how they ended. Limited per client IP (429).
	 */
	@PostMapping("/race")
	public RaceResult race() throws InterruptedException {
		return race.race();
	}
}
