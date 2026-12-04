package io.seatengine.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Seats a user has paid for. Created from exactly one confirmed hold ({@code booking.hold_id}
 * is unique), and keeps that hold's id so its Redis seat keys can be found again on cancel.
 */
public record Booking(UUID id, UUID holdId, UUID eventId, String userId, long totalCents, BookingStatus status,
		List<String> seatIds, Instant createdAt) {

	public boolean isOwnedBy(String candidateUserId) {
		return userId.equals(candidateUserId);
	}

	public Booking withStatus(BookingStatus newStatus) {
		return new Booking(id, holdId, eventId, userId, totalCents, newStatus, seatIds, createdAt);
	}
}
