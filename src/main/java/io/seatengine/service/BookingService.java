package io.seatengine.service;

import io.seatengine.domain.Booking;
import io.seatengine.domain.BookingStatus;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.Hold;
import io.seatengine.domain.HoldSnapshot;
import io.seatengine.domain.HoldStatus;
import io.seatengine.domain.ReservationException;
import io.seatengine.domain.SeatStatus;
import io.seatengine.infra.PaymentGateway;
import io.seatengine.infra.ReservationMetrics;
import io.seatengine.infra.PaymentResult;
import io.seatengine.persistence.BookingRepository;
import io.seatengine.persistence.EventSeatRepository;
import io.seatengine.persistence.HoldRepository;
import io.seatengine.strategy.SeatHoldStrategies;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Booking use cases: confirm a hold (pay, then book), read a booking, cancel it.
 *
 * <h2>Confirm in three steps</h2>
 * <ol>
 *   <li><b>Check</b> (short transaction): lock the hold row, check owner, status and expiry, and
 *       work out the price.</li>
 *   <li><b>Pay</b> (no transaction): call the payment gateway. It is kept outside any
 *       transaction because it is slow and its speed isn't under our control. Inside a
 *       transaction it would keep a pooled connection and the hold's row lock for the whole call:
 *       a pool of 10 connections and 2-second payments would cap the whole service at
 *       5 confirms per second, and release and the sweeper would queue up behind the lock.</li>
 *   <li><b>Book</b> (second transaction): lock the hold row again and check it again, because
 *       anything could have happened while we were paying. Only then turn the seats into BOOKED
 *       and write the booking.</li>
 * </ol>
 *
 * <h2>The hold may expire while payment is in flight: expiry wins, the payment is refunded</h2>
 * A booking is made only if the hold is still valid, by the database clock, when step 3 runs.
 * If it isn't (the sweeper expired it, its time ran out, the user released it, or a second
 * confirm got there first), the charge is refunded and the request fails with
 * {@code HOLD_EXPIRED} (410), {@code HOLD_RELEASED} (409) or {@code HOLD_ALREADY_CONFIRMED} (409).
 * This keeps one simple rule: seats are never booked by a hold whose time is up. A grace period
 * would be friendlier, but would mean "expired" seats can still be sold.
 *
 * <p>Steps 1 and 3 lock the same hold row that release and the sweeper lock, so the four can
 * never interleave on one hold: each sees the result of the one before.
 */
@Service
public class BookingService {

	private static final Logger log = LoggerFactory.getLogger(BookingService.class);

	private final HoldRepository holds;
	private final BookingRepository bookings;
	private final EventSeatRepository eventSeats;
	private final HoldExpiryService expiry;
	private final PaymentGateway payments;
	private final SeatHoldStrategies strategies;
	private final TransactionTemplate tx;
	private final ReservationMetrics metrics;
	private final SeatChangePublisher seatChanges;

	public BookingService(HoldRepository holds, BookingRepository bookings, EventSeatRepository eventSeats,
			HoldExpiryService expiry, PaymentGateway payments, SeatHoldStrategies strategies, TransactionTemplate tx,
			ReservationMetrics metrics, SeatChangePublisher seatChanges) {
		this.holds = holds;
		this.bookings = bookings;
		this.eventSeats = eventSeats;
		this.expiry = expiry;
		this.payments = payments;
		this.strategies = strategies;
		this.tx = tx;
		this.metrics = metrics;
		this.seatChanges = seatChanges;
	}

	/** What step 1 hands to step 2: the hold and how much to charge for it. */
	private record PendingCharge(Hold hold, long amountCents) {
	}

	/**
	 * Pays for an active hold and turns it into a confirmed booking. Not {@code @Transactional}:
	 * the payment call must happen between two transactions (see the class comment).
	 *
	 * @throws ReservationException {@code HOLD_NOT_FOUND}, {@code HOLD_NOT_OWNED}, {@code HOLD_EXPIRED},
	 *         {@code HOLD_RELEASED}, {@code HOLD_ALREADY_CONFIRMED} or {@code PAYMENT_FAILED}
	 */
	public Booking confirm(UUID holdId, String userId) {
		// Step 1: check.
		PendingCharge pending = withConfirmableHold(holdId, userId,
				hold -> new PendingCharge(hold, eventSeats.totalPriceCents(hold.eventId(), hold.seatIds())));

		// Step 2: pay, outside any transaction.
		PaymentResult.Approved payment = switch (payments.charge(holdId, userId, pending.amountCents())) {
			case PaymentResult.Approved approved -> approved;
			case PaymentResult.Declined declined -> throw new ReservationException(ErrorCode.PAYMENT_FAILED,
					"payment declined: " + declined.reason() + "; the hold is still active, you can retry",
					Map.of("reason", declined.reason()));
		};

		// Step 3: check again, then book. Any failure from here on means we took money for
		// nothing, so it is given back before the error goes to the client.
		Booking booking;
		try {
			booking = withConfirmableHold(holdId, userId, hold -> book(hold, pending.amountCents()));
		} catch (RuntimeException e) {
			refund(payment, holdId, e);
			throw e;
		}
		// Step 3 has committed: only now is the booking real enough to count.
		metrics.bookingConfirmed(strategies.active().name());
		strategies.active().seatsBooked(booking.eventId(), holdId, booking.seatIds());
		seatChanges.seatsChanged(booking.eventId(), booking.seatIds(), SeatStatus.BOOKED);
		return booking;
	}

	/**
	 * Returns a booking owned by the caller.
	 *
	 * @throws ReservationException {@code BOOKING_NOT_FOUND} or {@code BOOKING_NOT_OWNED}
	 */
	@Transactional(readOnly = true)
	public Booking getBooking(UUID bookingId, String userId) {
		Booking booking = bookings.find(bookingId).orElseThrow(() -> bookingNotFound(bookingId));
		requireOwner(booking, userId);
		return booking;
	}

	/**
	 * Cancels a confirmed booking and returns its seats to AVAILABLE. Cancelling an already
	 * cancelled booking changes nothing and returns it again, so retries are safe. (No refund
	 * policy is modelled; the mock payment is not reversed on cancel.)
	 *
	 * <p>The booking row is locked first, so two cancels of one booking run one at a time. The
	 * seat rows are locked in sorted order before they change, like every other seat write,
	 * which rules out deadlocks with concurrent holds. After commit the active strategy is told
	 * the seats are free (the Redis strategy deletes their keys).
	 *
	 * @throws ReservationException {@code BOOKING_NOT_FOUND} or {@code BOOKING_NOT_OWNED}
	 */
	public Booking cancel(UUID bookingId, String userId) {
		record Cancelled(Booking booking, boolean changed) {
		}
		Cancelled result = tx.execute(status -> {
			Booking booking = bookings.findForUpdate(bookingId).orElseThrow(() -> bookingNotFound(bookingId));
			requireOwner(booking, userId);
			if (booking.status() == BookingStatus.CANCELLED) {
				return new Cancelled(booking, false);
			}
			eventSeats.lockSeatsInOrder(booking.eventId(), booking.seatIds());
			int freed = eventSeats.releaseBookedSeats(booking.eventId(), booking.seatIds(), bookingId);
			if (freed != booking.seatIds().size()) {
				// Can't happen while the invariants hold; refuse rather than half-cancel.
				throw new IllegalStateException("booking " + bookingId + " owns only " + freed + " of its "
						+ booking.seatIds().size() + " seats");
			}
			bookings.markCancelled(bookingId);
			return new Cancelled(booking.withStatus(BookingStatus.CANCELLED), true);
		});
		if (result.changed()) {
			Booking booking = result.booking();
			strategies.active().seatsReleased(booking.eventId(), booking.holdId(), booking.seatIds());
			seatChanges.seatsChanged(booking.eventId(), booking.seatIds(), SeatStatus.AVAILABLE);
		}
		return result.booking();
	}

	/**
	 * Step 3's write, inside the transaction that has the hold row locked. If the hold somehow
	 * doesn't own all its seats any more, it throws and everything rolls back. With a correct
	 * strategy that can't happen; with the deliberately broken naive strategy, it is what stops
	 * a seat that two holds both "won" from being booked twice.
	 */
	private Booking book(Hold hold, long amountCents) {
		UUID bookingId = UUID.randomUUID();
		eventSeats.lockSeatsInOrder(hold.eventId(), hold.seatIds());
		int booked = eventSeats.bookHeldSeats(hold.eventId(), hold.seatIds(), hold.id(), bookingId);
		if (booked != hold.seatIds().size()) {
			throw new IllegalStateException("hold " + hold.id() + " owns only " + booked + " of its "
					+ hold.seatIds().size() + " seats");
		}
		Booking booking = bookings.insertConfirmed(bookingId, hold, amountCents);
		holds.updateStatus(hold.id(), HoldStatus.CONFIRMED);
		return booking;
	}

	/**
	 * Runs {@code action} in a transaction that holds the hold's row lock, but only if the caller
	 * owns the hold and it can still be confirmed. Otherwise it throws the matching error.
	 *
	 * <p>If the hold is past its expiry but the sweeper hasn't reached it, it is expired right
	 * here (lazy expiry) and the transaction <b>commits</b> before the error is thrown. Throwing
	 * inside the transaction would roll back the expiry and leave the seats HELD until the
	 * next sweep.
	 */
	private <T> T withConfirmableHold(UUID holdId, String userId, Function<Hold, T> action) {
		record Checked<T>(T value, ReservationException error, List<Hold> expiredHere) {
		}
		Checked<T> checked = tx.execute(status -> {
			HoldSnapshot snapshot = holds.findForUpdate(holdId).orElseThrow(() -> holdNotFound(holdId));
			Hold hold = snapshot.hold();
			if (!hold.isOwnedBy(userId)) {
				throw new ReservationException(ErrorCode.HOLD_NOT_OWNED, "hold belongs to another user");
			}
			Optional<ReservationException> error = hold.confirmationError(snapshot.now());
			if (error.isEmpty()) {
				return new Checked<>(action.apply(hold), null, List.of());
			}
			List<Hold> expiredHere = hold.isExpiredButUnswept(snapshot.now())
					? expiry.expireLocked(List.of(hold))
					: List.<Hold>of();
			return new Checked<T>(null, error.get(), expiredHere);
		});
		expiry.notifyReleased(checked.expiredHere());
		if (checked.error() != null) {
			throw checked.error();
		}
		return checked.value();
	}

	/**
	 * Gives the money back after step 3 failed. If the refund itself fails, the original error
	 * still goes to the client and the failure is logged with the payment reference: that money
	 * then needs reconciling by hand (a real system would queue the refund and retry it).
	 */
	private void refund(PaymentResult.Approved payment, UUID holdId, RuntimeException cause) {
		try {
			payments.refund(payment.paymentRef());
			log.info("Refunded payment {} for hold {}: {}", payment.paymentRef(), holdId, cause.getMessage());
		} catch (RuntimeException refundError) {
			cause.addSuppressed(refundError);
			log.error("Refund FAILED for payment {} of hold {}; needs manual reconciliation",
					payment.paymentRef(), holdId, refundError);
		}
	}

	private static void requireOwner(Booking booking, String userId) {
		if (!booking.isOwnedBy(userId)) {
			throw new ReservationException(ErrorCode.BOOKING_NOT_OWNED, "booking belongs to another user");
		}
	}

	private static ReservationException holdNotFound(UUID holdId) {
		return new ReservationException(ErrorCode.HOLD_NOT_FOUND, "hold " + holdId + " does not exist");
	}

	private static ReservationException bookingNotFound(UUID bookingId) {
		return new ReservationException(ErrorCode.BOOKING_NOT_FOUND, "booking " + bookingId + " does not exist");
	}
}
