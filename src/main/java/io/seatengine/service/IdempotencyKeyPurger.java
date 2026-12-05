package io.seatengine.service;

import io.seatengine.infra.LogContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes expired idempotency keys every {@code reservation.idempotency.purge-interval}, so the
 * table doesn't grow forever. Correctness doesn't depend on it: an expired key is treated as
 * free when it is next used, whether or not it has been purged. Several instances may run it at
 * once; they just delete different rows (or nothing).
 */
@Component
public class IdempotencyKeyPurger {

	private static final Logger log = LoggerFactory.getLogger(IdempotencyKeyPurger.class);

	private final IdempotencyService idempotency;

	public IdempotencyKeyPurger(IdempotencyService idempotency) {
		this.idempotency = idempotency;
	}

	@Scheduled(fixedDelayString = "${reservation.idempotency.purge-interval}",
			initialDelayString = "${reservation.idempotency.purge-interval}")
	void purge() {
		try (var ignored = LogContext.backgroundJob("purge")) {
			try {
				int deleted = idempotency.purgeExpired();
				if (deleted > 0) {
					log.info("Purged {} expired idempotency keys", deleted);
				}
			} catch (RuntimeException e) {
				log.warn("Idempotency key purge failed, retrying next run: {}", e.getMessage());
			}
		}
	}
}
