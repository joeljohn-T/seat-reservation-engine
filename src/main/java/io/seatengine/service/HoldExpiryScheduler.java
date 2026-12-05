package io.seatengine.service;

import io.seatengine.infra.LogContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs {@link HoldExpiryService#sweep()} every {@code reservation.expiry.sweep-interval}
 * (fixed delay: the pause starts when the previous run ends, so runs never overlap within one
 * instance). Several app instances may each run it; {@code SKIP LOCKED} keeps them apart.
 *
 * <p>Turned off with {@code reservation.expiry.sweeper-enabled=false}. Tests do that and call
 * {@code sweep()} themselves, so a background run can't change a hold in the middle of a test.
 */
@Component
@ConditionalOnProperty(name = "reservation.expiry.sweeper-enabled", havingValue = "true", matchIfMissing = true)
public class HoldExpiryScheduler {

	private static final Logger log = LoggerFactory.getLogger(HoldExpiryScheduler.class);

	private final HoldExpiryService expiry;

	public HoldExpiryScheduler(HoldExpiryService expiry) {
		this.expiry = expiry;
	}

	@Scheduled(fixedDelayString = "${reservation.expiry.sweep-interval}")
	void sweep() {
		try (var ignored = LogContext.backgroundJob("sweep")) {
			try {
				int expired = expiry.sweep();
				if (expired > 0) {
					log.info("Expired {} holds", expired);
				}
			} catch (RuntimeException e) {
				// Nothing is lost: the failed batch rolled back and the next run picks it up again.
				log.warn("Hold expiry sweep failed, retrying next run: {}", e.getMessage());
			}
		}
	}
}
