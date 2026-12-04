package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.api.BookingController.BookingResponse;
import io.seatengine.domain.BookingStatus;
import io.seatengine.support.InvariantChecker;
import io.seatengine.support.ScriptedPaymentGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class BookingApiIntegrationTest extends AbstractIntegrationTest {

	@Autowired
	private ScriptedPaymentGateway payments;

	private UUID eventId;

	@BeforeEach
	void setUp() {
		payments.reset();
		eventId = createEvent(createVenue(2, 10).id()).id();
	}

	@Test
	void confirmPaysAndBooksTheHeldSeats() {
		UUID holdId = holdSeats(eventId, "alice", "R0-1", "R0-2");

		BookingResponse booking = confirm(holdId, "alice")
				.expectStatus().isCreated()
				.expectHeader().exists("Location")
				.expectBody(BookingResponse.class)
				.returnResult().getResponseBody();

		assertThat(booking.status()).isEqualTo(BookingStatus.CONFIRMED);
		assertThat(booking.holdId()).isEqualTo(holdId);
		assertThat(booking.seatIds()).containsExactly("R0-1", "R0-2");
		assertThat(booking.totalCents()).isEqualTo(10_000);
		assertThat(seatStatus(eventId, "R0-1")).isEqualTo("BOOKED");
		assertThat(holdStatus(holdId)).isEqualTo("CONFIRMED");
		assertThat(payments.chargesFor(holdId)).isEqualTo(1);
		assertThat(payments.refundsFor(holdId)).isZero();
		client.get().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "alice")
				.exchange()
				.expectBody().jsonPath("$.status").isEqualTo("CONFIRMED");
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	@Test
	void onlyTheOwnerCanConfirmAndUnknownHoldIs404() {
		UUID holdId = holdSeats(eventId, "alice", "R0-3");

		confirm(holdId, "mallory")
				.expectStatus().isForbidden()
				.expectBody().jsonPath("$.code").isEqualTo("HOLD_NOT_OWNED");
		confirm(UUID.randomUUID(), "alice")
				.expectStatus().isNotFound()
				.expectBody().jsonPath("$.code").isEqualTo("HOLD_NOT_FOUND");
		assertThat(payments.chargesFor(holdId)).isZero();
	}

	@Test
	void declinedPaymentKeepsTheHoldSoTheUserCanRetry() {
		UUID holdId = holdSeats(eventId, "dave", "R0-4");
		payments.declineFor("dave");

		confirm(holdId, "dave")
				.expectStatus().isEqualTo(402)
				.expectHeader().contentType(MediaType.APPLICATION_PROBLEM_JSON)
				.expectBody().jsonPath("$.code").isEqualTo("PAYMENT_FAILED");
		assertThat(holdStatus(holdId)).isEqualTo("ACTIVE");
		assertThat(seatStatus(eventId, "R0-4")).isEqualTo("HELD");

		payments.approveFor("dave");
		confirm(holdId, "dave").expectStatus().isCreated();
		assertThat(seatStatus(eventId, "R0-4")).isEqualTo("BOOKED");
	}

	@Test
	void confirmingTwiceIsRefusedBeforeChargingAgain() {
		UUID holdId = holdSeats(eventId, "alice", "R0-5");
		confirm(holdId, "alice").expectStatus().isCreated();

		confirm(holdId, "alice")
				.expectStatus().isEqualTo(409)
				.expectBody().jsonPath("$.code").isEqualTo("HOLD_ALREADY_CONFIRMED");
		assertThat(payments.chargesFor(holdId)).isEqualTo(1);
		assertThat(bookingCount(holdId)).isEqualTo(1);
	}

	@Test
	void releasedHoldCannotBeConfirmed() {
		UUID holdId = holdSeats(eventId, "alice", "R0-6");
		client.delete().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "alice")
				.exchange().expectStatus().isNoContent();

		confirm(holdId, "alice")
				.expectStatus().isEqualTo(409)
				.expectBody().jsonPath("$.code").isEqualTo("HOLD_RELEASED");
		assertThat(payments.chargesFor(holdId)).isZero();
	}

	@Test
	void expiredButUnsweptHoldIsRefusedAndExpiredOnTheSpot() {
		UUID holdId = holdSeats(eventId, "alice", "R0-7");
		expireNow(holdId);

		confirm(holdId, "alice")
				.expectStatus().isEqualTo(410)
				.expectBody().jsonPath("$.code").isEqualTo("HOLD_EXPIRED");
		assertThat(payments.chargesFor(holdId)).isZero();
		assertThat(holdStatus(holdId)).isEqualTo("EXPIRED");
		assertThat(seatStatus(eventId, "R0-7")).isEqualTo("AVAILABLE");
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	@Test
	void ownerCanReadTheBookingOthersCannot() {
		UUID bookingId = book("alice", "R1-1");

		client.get().uri("/api/v1/bookings/{id}", bookingId).header("X-User-Id", "alice")
				.exchange()
				.expectStatus().isOk()
				.expectBody()
				.jsonPath("$.status").isEqualTo("CONFIRMED")
				.jsonPath("$.seatIds").isEqualTo(List.of("R1-1"))
				.jsonPath("$.totalCents").isEqualTo(5000);
		client.get().uri("/api/v1/bookings/{id}", bookingId).header("X-User-Id", "mallory")
				.exchange()
				.expectStatus().isForbidden()
				.expectBody().jsonPath("$.code").isEqualTo("BOOKING_NOT_OWNED");
		client.get().uri("/api/v1/bookings/{id}", UUID.randomUUID()).header("X-User-Id", "alice")
				.exchange()
				.expectStatus().isNotFound()
				.expectBody().jsonPath("$.code").isEqualTo("BOOKING_NOT_FOUND");
	}

	@Test
	void cancelFreesTheSeatsIsIdempotentAndTheSeatCanBeSoldAgain() {
		UUID bookingId = book("alice", "R1-2");

		cancel(bookingId, "mallory")
				.expectStatus().isForbidden()
				.expectBody().jsonPath("$.code").isEqualTo("BOOKING_NOT_OWNED");
		cancel(bookingId, "alice")
				.expectStatus().isOk()
				.expectBody().jsonPath("$.status").isEqualTo("CANCELLED");
		cancel(bookingId, "alice")
				.expectStatus().isOk()
				.expectBody().jsonPath("$.status").isEqualTo("CANCELLED");

		assertThat(seatStatus(eventId, "R1-2")).isEqualTo("AVAILABLE");
		assertThat(jdbc.queryForObject("SELECT status FROM booking_seat WHERE booking_id = ?", String.class, bookingId))
				.isEqualTo("CANCELLED");

		// Re-selling the seat creates a second booking_seat row for it; the unique index allows
		// that because the first one is CANCELLED.
		UUID secondBooking = book("bob", "R1-2");
		assertThat(secondBooking).isNotEqualTo(bookingId);
		assertThat(seatStatus(eventId, "R1-2")).isEqualTo("BOOKED");
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	@Test
	void afterConfirmingTheUserCanHoldAgainButCannotReleaseTheConfirmedHold() {
		UUID holdId = holdSeats(eventId, "carol", "R1-3");
		confirm(holdId, "carol").expectStatus().isCreated();

		holdSeats(eventId, "carol", "R1-4");
		client.delete().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "carol")
				.exchange()
				.expectStatus().isEqualTo(409)
				.expectBody().jsonPath("$.code").isEqualTo("HOLD_ALREADY_CONFIRMED");
	}

	private UUID book(String userId, String seatId) {
		UUID holdId = holdSeats(eventId, userId, seatId);
		return confirm(holdId, userId)
				.expectStatus().isCreated()
				.expectBody(BookingResponse.class)
				.returnResult().getResponseBody().id();
	}

	private RestTestClient.ResponseSpec cancel(UUID bookingId, String userId) {
		return client.post().uri("/api/v1/bookings/{id}/cancel", bookingId)
				.header("X-User-Id", userId)
				.exchange();
	}
}
