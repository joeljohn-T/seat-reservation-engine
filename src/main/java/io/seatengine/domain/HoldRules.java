package io.seatengine.domain;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Pure validation rules for a hold request. No database access, so they are unit-tested directly. */
public final class HoldRules {

	private HoldRules() {
	}

	/**
	 * Validates the requested seat ids and returns them sorted.
	 *
	 * <p>Sorting matters for concurrency: strategies that lock rows lock them in this order, and
	 * when every transaction locks in the same order, two transactions can't wait on each other
	 * in a cycle (deadlock).
	 *
	 * @throws ReservationException {@code INVALID_SEAT_SELECTION} for an empty list, blank or
	 *         duplicate ids; {@code TOO_MANY_SEATS} above {@code maxSeatsPerHold}
	 */
	public static List<String> normalizeSeatIds(List<String> seatIds, int maxSeatsPerHold) {
		if (seatIds == null || seatIds.isEmpty()) {
			throw new ReservationException(ErrorCode.INVALID_SEAT_SELECTION, "select at least one seat");
		}
		Set<String> unique = new HashSet<>();
		for (String seatId : seatIds) {
			if (seatId == null || seatId.isBlank()) {
				throw new ReservationException(ErrorCode.INVALID_SEAT_SELECTION, "seat ids must not be blank");
			}
			if (!unique.add(seatId)) {
				throw new ReservationException(ErrorCode.INVALID_SEAT_SELECTION, "seat " + seatId + " is listed twice");
			}
		}
		if (unique.size() > maxSeatsPerHold) {
			throw new ReservationException(ErrorCode.TOO_MANY_SEATS,
					"at most " + maxSeatsPerHold + " seats per hold", Map.of("maxSeatsPerHold", maxSeatsPerHold));
		}
		return unique.stream().sorted().toList();
	}
}
