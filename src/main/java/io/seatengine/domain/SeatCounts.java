package io.seatengine.domain;

/** Number of seats of an event in each status. */
public record SeatCounts(int available, int held, int booked) {

	public int total() {
		return available + held + booked;
	}
}
