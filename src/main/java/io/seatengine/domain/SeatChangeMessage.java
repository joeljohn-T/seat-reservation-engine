package io.seatengine.domain;

import java.util.List;
import java.util.UUID;

/**
 * One change to an event's seats, as sent over Redis Pub/Sub to every app instance and from
 * there to the browsers watching that event.
 *
 * @param eventId the event whose seats changed
 * @param type    {@link Type#SEATS}: the listed seats now have the listed status;
 *                {@link Type#RESET}: everything changed, reload the whole seat map
 * @param seats   the changed seats (empty for RESET)
 */
public record SeatChangeMessage(UUID eventId, Type type, List<SeatChange> seats) {

	public enum Type {
		SEATS,
		RESET
	}

	/** A seat and its new status. */
	public record SeatChange(String seatId, SeatStatus status) {
	}

	/** The given seats all moved to {@code status}. */
	public static SeatChangeMessage seats(UUID eventId, List<String> seatIds, SeatStatus status) {
		return new SeatChangeMessage(eventId, Type.SEATS,
				seatIds.stream().map(id -> new SeatChange(id, status)).toList());
	}

	/** Every seat of the event may have changed. */
	public static SeatChangeMessage reset(UUID eventId) {
		return new SeatChangeMessage(eventId, Type.RESET, List.of());
	}
}
