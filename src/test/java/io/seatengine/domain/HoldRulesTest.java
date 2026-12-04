package io.seatengine.domain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HoldRulesTest {

	@Test
	void returnsSeatIdsSortedSoLocksAreAlwaysTakenInTheSameOrder() {
		assertThat(HoldRules.normalizeSeatIds(List.of("B-2", "A-10", "A-1"), 8))
				.containsExactly("A-1", "A-10", "B-2");
	}

	@Test
	void acceptsExactlyTheMaximum() {
		assertThat(HoldRules.normalizeSeatIds(List.of("1", "2", "3", "4", "5", "6", "7", "8"), 8)).hasSize(8);
	}

	@Test
	void rejectsMoreThanTheMaximum() {
		assertThatThrownBy(() -> HoldRules.normalizeSeatIds(List.of("1", "2", "3"), 2))
				.isInstanceOfSatisfying(ReservationException.class, e -> {
					assertThat(e.code()).isEqualTo(ErrorCode.TOO_MANY_SEATS);
					assertThat(e.properties()).containsEntry("maxSeatsPerHold", 2);
				});
	}

	@Test
	void rejectsEmptyNullBlankAndDuplicateSelections() {
		for (List<String> bad : List.of(List.<String>of(), List.of("A-1", " "), List.of("A-1", "A-1"), Arrays.asList("A-1", null))) {
			assertThatThrownBy(() -> HoldRules.normalizeSeatIds(bad, 8))
					.isInstanceOfSatisfying(ReservationException.class,
							e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_SEAT_SELECTION));
		}
		assertThatThrownBy(() -> HoldRules.normalizeSeatIds(null, 8)).isInstanceOf(ReservationException.class);
	}
}
