package io.seatengine.service;

import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.IdempotencyRecord;
import io.seatengine.domain.ReservationException;
import io.seatengine.domain.StoredResponse;
import io.seatengine.persistence.IdempotencyKeyRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * Makes a POST safe to retry: requests that carry the same {@code Idempotency-Key} (per user)
 * run at most once, and every one of them gets the same response.
 *
 * <h2>How one request goes through it</h2>
 * <ol>
 *   <li>{@link #claim}: try to insert the key with {@code INSERT ... ON CONFLICT DO NOTHING}.
 *       The primary key {@code (user_id, key)} lets only one insert succeed, even when 100
 *       requests with the key arrive at the same moment. The winner runs the request.</li>
 *   <li>Every other request reads the row. A different request hash means the key is being
 *       reused for something else: 422. A stored response is returned as is. No response yet
 *       means the winner is still running: wait (polling with backoff) until it finishes, up to
 *       {@code wait-timeout}, then give up with 409 and Retry-After.</li>
 *   <li>{@link #complete}: the winner stores its response. A 5xx is not stored; the claim is
 *       deleted instead, so a retry runs the request again (see below).</li>
 * </ol>
 *
 * <h2>Why it is safe</h2>
 * The only "lock" is the row itself, and it is taken by one atomic INSERT, so there is no window
 * in which two requests can both believe they own a key. No database transaction or connection
 * is held while the request runs or while a duplicate waits; a waiting duplicate only costs a
 * thread and a short query every few hundred milliseconds.
 *
 * <h2>What is stored, and what is not</h2>
 * 2xx and 4xx responses are final answers to the request, so they are stored and replayed:
 * a retry of a hold that got 409 SEAT_UNAVAILABLE gets that 409 again, even if the seat has
 * become free meanwhile. A new attempt needs a new key. 5xx responses (an unexpected error, or
 * 503 CONTENTION after a lock timeout) mean the request failed before finishing, so it is
 * worth running again. The operations behind both endpoints protect themselves as well
 * (one active hold per user, a hold can be confirmed once), so even a re-run can't double up.
 *
 * <h2>Expired and abandoned keys</h2>
 * Keys live for {@code key-ttl} (24h); after that the same key starts a new request. If the
 * request that claimed a key dies without answering (instance crash), the key would wait
 * forever, so a claim older than {@code abandon-after} with no response may be deleted and
 * claimed again. Both deletes re-check their condition in SQL, so they can't remove a claim
 * that another request has just made.
 */
@Service
public class IdempotencyService {

	private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

	private static final Duration FIRST_POLL_DELAY = Duration.ofMillis(20);
	private static final Duration MAX_POLL_DELAY = Duration.ofMillis(200);
	private static final int PURGE_BATCH = 1000;

	/** What {@link #claim} decided: run the request now, or answer with a stored response. */
	public sealed interface Claim {

		/** This request owns the key: run it, then call {@link #complete}. */
		record Owned() implements Claim {
		}

		/** The same request already ran: send this response back without running it again. */
		record Replay(StoredResponse response) implements Claim {
		}
	}

	private final IdempotencyKeyRepository keys;
	private final ReservationProperties.Idempotency settings;

	public IdempotencyService(IdempotencyKeyRepository keys, ReservationProperties properties) {
		this.keys = keys;
		this.settings = properties.idempotency();
	}

	/**
	 * Claims the key for this request, or finds the response of the request that claimed it
	 * first, waiting for that request to finish if needed.
	 *
	 * @throws ReservationException {@code IDEMPOTENCY_KEY_REUSED} if the key belongs to a
	 *         different request, or {@code IDEMPOTENCY_KEY_IN_PROGRESS} if the first request
	 *         didn't finish within the wait timeout
	 */
	public Claim claim(String userId, String key, String requestHash) {
		long deadline = System.nanoTime() + settings.waitTimeout().toNanos();
		Duration pollDelay = FIRST_POLL_DELAY;
		while (true) {
			if (keys.tryClaim(userId, key, requestHash, settings.keyTtl())) {
				return new Claim.Owned();
			}
			Optional<IdempotencyRecord> found = keys.find(userId, key, settings.abandonAfter());
			if (found.isEmpty()) {
				continue;  // the owner failed with a 5xx and gave the key up: try to claim it
			}
			IdempotencyRecord record = found.get();
			if (record.expired()) {
				keys.deleteIfExpired(userId, key);
				continue;
			}
			if (!record.requestHash().equals(requestHash)) {
				throw new ReservationException(ErrorCode.IDEMPOTENCY_KEY_REUSED,
						"this Idempotency-Key was already used for a different request; use a new key");
			}
			if (record.completed()) {
				return new Claim.Replay(record.response());
			}
			if (record.abandoned()) {
				log.warn("Taking over abandoned Idempotency-Key {} of user {}", key, userId);
				keys.deleteIfAbandoned(userId, key, settings.abandonAfter());
				continue;
			}
			if (System.nanoTime() >= deadline) {
				throw new ReservationException(ErrorCode.IDEMPOTENCY_KEY_IN_PROGRESS,
						"a request with this Idempotency-Key is still running; retry to get its response",
						Map.of(), Duration.ofSeconds(1));
			}
			sleep(pollDelay);
			pollDelay = min(pollDelay.multipliedBy(2), MAX_POLL_DELAY);
		}
	}

	/**
	 * Stores the response of the request that owns the key. A 5xx is not stored: the claim is
	 * given up instead, so a retry runs the request again. If storing fails, the claim is given
	 * up too, and the error is only logged: the client still gets its real response.
	 */
	public void complete(String userId, String key, StoredResponse response) {
		if (response.status() >= 500) {
			release(userId, key);
			return;
		}
		try {
			keys.saveResponse(userId, key, response);
		} catch (RuntimeException e) {
			log.error("Could not store the response for Idempotency-Key {} of user {}", key, userId, e);
			release(userId, key);
		}
	}

	/**
	 * Gives up a claim without storing a response, so the next request with the key runs.
	 * Failures are only logged: the claim then counts as abandoned after {@code abandon-after}.
	 */
	public void release(String userId, String key) {
		try {
			keys.deletePending(userId, key);
		} catch (RuntimeException e) {
			log.error("Could not release Idempotency-Key {} of user {}", key, userId, e);
		}
	}

	/**
	 * Deletes expired keys in batches until none are left.
	 *
	 * @return how many were deleted
	 */
	public int purgeExpired() {
		int total = 0;
		int deleted;
		do {
			deleted = keys.deleteExpired(PURGE_BATCH);
			total += deleted;
		} while (deleted == PURGE_BATCH);
		return total;
	}

	private static Duration min(Duration a, Duration b) {
		return a.compareTo(b) <= 0 ? a : b;
	}

	private static void sleep(Duration delay) {
		try {
			Thread.sleep(delay);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("interrupted while waiting for an idempotent request", e);
		}
	}
}
