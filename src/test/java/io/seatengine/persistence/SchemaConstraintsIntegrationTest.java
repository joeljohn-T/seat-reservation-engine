package io.seatengine.persistence;

import io.seatengine.AbstractIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Proves the database-level guards work on their own, by bypassing the application and
 * writing rows with raw SQL. These are the protections that hold even if a strategy has a bug.
 */
class SchemaConstraintsIntegrationTest extends AbstractIntegrationTest {

	private UUID eventId;

	@BeforeEach
	void createEvent() {
		eventId = createEvent(createVenue(1, 2).id()).id();
	}

	@Test
	void partialUniqueIndexRejectsSecondConfirmedBookingOfSameSeat() {
		insertConfirmedBookingSeat("R0-1");

		assertThatThrownBy(() -> insertConfirmedBookingSeat("R0-1"))
				.isInstanceOf(DuplicateKeyException.class)
				.hasMessageContaining("booking_seat_one_confirmed_per_seat");
	}

	@Test
	void seatCanBeBookedAgainAfterItsBookingIsCancelled() {
		UUID first = insertConfirmedBookingSeat("R0-2");
		jdbc.update("UPDATE booking_seat SET status = 'CANCELLED' WHERE booking_id = ?", first);

		assertThatCode(() -> insertConfirmedBookingSeat("R0-2")).doesNotThrowAnyException();
	}

	@Test
	void userCannotHaveTwoActiveHoldsForSameEvent() {
		insertHold("user-1", "ACTIVE");

		assertThatThrownBy(() -> insertHold("user-1", "ACTIVE"))
				.isInstanceOf(DuplicateKeyException.class)
				.hasMessageContaining("hold_one_active_per_user");
		assertThatCode(() -> insertHold("user-1", "EXPIRED")).doesNotThrowAnyException();
	}

	@Test
	void seatStatusMustAgreeWithHoldAndBookingColumns() {
		assertThatThrownBy(() -> jdbc.update(
				"UPDATE event_seat SET status = 'HELD' WHERE event_id = ? AND seat_id = 'R0-1'", eventId))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("event_seat_status_consistent");
	}

	private UUID insertHold(String userId, String status) {
		UUID holdId = UUID.randomUUID();
		jdbc.update("INSERT INTO hold (id, event_id, user_id, status, expires_at) VALUES (?, ?, ?, ?, now() + interval '10 minutes')",
				holdId, eventId, userId, status);
		return holdId;
	}

	/** Inserts a hold, a confirmed booking for it, and one confirmed booking_seat row; returns the booking id. */
	private UUID insertConfirmedBookingSeat(String seatId) {
		UUID holdId = insertHold("user-" + UUID.randomUUID(), "CONFIRMED");
		UUID bookingId = UUID.randomUUID();
		jdbc.update("INSERT INTO booking (id, hold_id, event_id, user_id, total_cents, status) VALUES (?, ?, ?, 'u', 5000, 'CONFIRMED')",
				bookingId, holdId, eventId);
		jdbc.update("INSERT INTO booking_seat (booking_id, event_id, seat_id, status) VALUES (?, ?, ?, 'CONFIRMED')",
				bookingId, eventId, seatId);
		return bookingId;
	}
}
