package io.seatengine.service;

import io.seatengine.infra.LogContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Creates the demo event at startup (if it doesn't exist yet) and resets it every
 * {@code reservation.demo.reset-interval}, so the public demo never stays sold out. The first
 * reset runs one interval after startup, not at startup.
 *
 * <p>With several instances each one runs the reset on its own schedule. That is harmless: a
 * reset locks the same rows in the same order as any other, so two resets simply run one after
 * the other, and the second finds nothing to change.
 */
@Component
@ConditionalOnBooleanProperty(name = "reservation.demo.enabled")
public class DemoJobs implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(DemoJobs.class);

	private final DemoService demo;

	public DemoJobs(DemoService demo) {
		this.demo = demo;
	}

	@Override
	public void run(ApplicationArguments args) {
		try (var ignored = LogContext.backgroundJob("demo-seed")) {
			demo.ensureDemoEvent();
		}
	}

	@Scheduled(fixedDelayString = "${reservation.demo.reset-interval}", initialDelayString = "${reservation.demo.reset-interval}")
	void scheduledReset() {
		try (var ignored = LogContext.backgroundJob("demo-reset")) {
			try {
				demo.reset();
			} catch (RuntimeException e) {
				// The reset rolled back as a whole; the next run tries again.
				log.warn("Scheduled demo reset failed, retrying next run: {}", e.getMessage());
			}
		}
	}
}
