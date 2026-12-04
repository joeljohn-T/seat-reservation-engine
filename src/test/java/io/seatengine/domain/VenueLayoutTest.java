package io.seatengine.domain;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VenueLayoutTest {

	@Test
	void expandsSectionsAndRowsIntoNumberedSeats() {
		VenueLayout layout = new VenueLayout(List.of(
				new VenueLayout.Section("Floor", List.of(new VenueLayout.Row("A", 3), new VenueLayout.Row("B", 2))),
				new VenueLayout.Section("Balcony", List.of(new VenueLayout.Row("K", 1)))));

		List<VenueLayout.Seat> seats = layout.seats();

		assertThat(seats).extracting(VenueLayout.Seat::seatId)
				.containsExactly("A-1", "A-2", "A-3", "B-1", "B-2", "K-1");
		assertThat(seats.get(5)).isEqualTo(new VenueLayout.Seat("K-1", "Balcony", "K", 1));
	}

	@Test
	void rejectsRowLabelReusedInAnotherSection() {
		VenueLayout layout = new VenueLayout(List.of(
				new VenueLayout.Section("Floor", List.of(new VenueLayout.Row("A", 3))),
				new VenueLayout.Section("Balcony", List.of(new VenueLayout.Row("A", 3)))));

		assertThatThrownBy(layout::seats)
				.isInstanceOf(ReservationException.class)
				.satisfies(e -> assertThat(((ReservationException) e).code()).isEqualTo(ErrorCode.INVALID_LAYOUT))
				.hasMessageContaining("row label 'A'");
	}

	@Test
	void rejectsDuplicateSectionNames() {
		VenueLayout layout = new VenueLayout(List.of(
				new VenueLayout.Section("Floor", List.of(new VenueLayout.Row("A", 1))),
				new VenueLayout.Section("Floor", List.of(new VenueLayout.Row("B", 1)))));

		assertThatThrownBy(layout::seats).hasMessageContaining("duplicate section name");
	}

	@Test
	void rejectsMoreThanMaxSeats() {
		// 41 rows x 500 seats = 20,500 > 20,000
		List<VenueLayout.Row> rows = IntStream.range(0, 41)
				.mapToObj(i -> new VenueLayout.Row("R" + i, 500))
				.toList();
		VenueLayout layout = new VenueLayout(List.of(new VenueLayout.Section("Huge", rows)));

		assertThatThrownBy(layout::seats).hasMessageContaining("at most " + VenueLayout.MAX_SEATS);
	}
}
