package io.seatengine.domain;

/**
 * Public view of one seat for one event, used for the seat map. Deliberately omits
 * {@code hold_id} and {@code booking_id}: clients only need to know whether a seat is free.
 */
public record EventSeat(String seatId, String section, String rowLabel, int seatNumber, int priceCents, SeatStatus status) {
}
