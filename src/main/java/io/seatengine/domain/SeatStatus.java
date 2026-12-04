package io.seatengine.domain;

/** Status of one seat for one event, stored in {@code event_seat.status}. */
public enum SeatStatus {
	AVAILABLE,
	HELD,
	BOOKED
}
