package io.seatengine.service;

import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.Hold;
import io.seatengine.domain.SeatStatus;
import io.seatengine.infra.ReservationMetrics;
import io.seatengine.persistence.EventSeatRepository;
import io.seatengine.persistence.HoldRepository;
import io.seatengine.strategy.SeatHoldStrategies;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Expires holds whose time has run out and returns their seats to AVAILABLE. Three callers:
 * the scheduled sweeper ({@link #sweep}), a user starting a new hold while their old one is
 * expired but not yet swept ({@link #expireOwnExpiredHold}), and a confirm that finds its hold
 * expired ({@link #expireLocked}).
 *
 * <p><b>Why it is safe to run concurrently:</b> a hold is only expired by a transaction that
 * holds its row lock. Sweepers find holds with {@code FOR UPDATE SKIP LOCKED}, so two sweepers
 * (or a sweeper and a confirm or release) never work on the same hold at the same time.
 * Whoever gets the lock first decides; the others either skip the row or, after waiting,
 * see that it is no longer ACTIVE.
 */
@Service
public class HoldExpiryService {

	private final HoldRepository holds;
	private final EventSeatRepository eventSeats;
	private final SeatHoldStrategies strategies;
	private final TransactionTemplate tx;
	private final ReservationMetrics metrics;
	private final SeatChangePublisher seatChanges;
	private final int batchSize;

	public HoldExpiryService(HoldRepository holds, EventSeatRepository eventSeats, SeatHoldStrategies strategies,
			TransactionTemplate tx, ReservationMetrics metrics, SeatChangePublisher seatChanges,
			ReservationProperties properties) {
		this.holds = holds;
		this.eventSeats = eventSeats;
		this.strategies = strategies;
		this.tx = tx;
		this.metrics = metrics;
		this.seatChanges = seatChanges;
		this.batchSize = properties.expiry().batchSize();
	}

	/**
	 * Expires every ACTIVE hold whose expiry time has passed, in batches of
	 * {@code reservation.expiry.batch-size}, one transaction per batch. Keeps going until a batch
	 * comes back smaller than the batch size, so a backlog is cleared in one run. Short
	 * transactions keep row locks brief, so confirms and releases waiting on them aren't held up.
	 *
	 * @return how many holds this call expired
	 */
	public int sweep() {
		int total = 0;
		List<Hold> expired;
		do {
			expired = tx.execute(status -> expireLocked(holds.lockExpiredActive(batchSize)));
			notifyReleased(expired);
			total += expired.size();
		} while (expired.size() == batchSize);
		return total;
	}

	/**
	 * Expires this user's hold for the event if it is still ACTIVE but past its expiry time.
	 * Called when a new hold was refused with {@code ACTIVE_HOLD_EXISTS}, so the user doesn't
	 * have to wait for the next sweep before holding again.
	 *
	 * @return true if a hold was expired (the caller may retry), false if there was nothing to expire
	 */
	public boolean expireOwnExpiredHold(UUID eventId, String userId) {
		List<Hold> expired = tx.execute(status -> expireLocked(holds.lockExpiredActiveOfUser(eventId, userId)));
		notifyReleased(expired);
		return !expired.isEmpty();
	}

	/**
	 * Marks holds EXPIRED and frees their seats, inside the caller's transaction. The caller must
	 * already hold the holds' row locks, and must call {@link #notifyReleased} after commit.
	 *
	 * @return the same holds, for {@link #notifyReleased}
	 */
	public List<Hold> expireLocked(List<Hold> lockedHolds) {
		if (lockedHolds.isEmpty()) {
			return lockedHolds;
		}
		List<UUID> ids = lockedHolds.stream().map(Hold::id).toList();
		holds.markExpired(ids);
		eventSeats.releaseSeatsOfHolds(ids);
		countAfterCommit(lockedHolds.size());
		return lockedHolds;
	}

	/**
	 * Adds to {@code holds.expired} only once the surrounding transaction has committed, so an
	 * expiry that is rolled back is never counted. One place covers every path: sweeper, lazy
	 * expiry on a new hold, on release and on confirm.
	 */
	private void countAfterCommit(int expired) {
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			throw new IllegalStateException("expireLocked must run inside a transaction");
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				metrics.holdsExpired(expired);
			}
		});
	}

	/**
	 * Tells the active strategy that these holds' seats are free (the holds expired or were
	 * released), so it can drop state it keeps outside Postgres (Redis keys). Call only after the
	 * transaction that freed the seats has committed:
	 * deleting the keys earlier would let a new hold pass the Redis gate for seats that Postgres
	 * still shows as HELD. The same goes for live seat streams, which are told the seats are
	 * AVAILABLE again.
	 */
	public void notifyReleased(List<Hold> endedHolds) {
		for (Hold hold : endedHolds) {
			strategies.active().seatsReleased(hold.eventId(), hold.id(), hold.seatIds());
			seatChanges.seatsChanged(hold.eventId(), hold.seatIds(), SeatStatus.AVAILABLE);
		}
	}
}
