package io.seatengine.domain;

/** Lifecycle of a booking, stored in {@code booking.status} and copied to {@code booking_seat.status}. */
public enum BookingStatus {
	CONFIRMED,
	CANCELLED
}
