package io.seatengine.domain;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The physical layout of a venue: sections, each with labelled rows of numbered seats.
 *
 * <p>A seat's id is {@code <rowLabel>-<seatNumber>} (for example {@code A-12}), so row labels
 * must be unique across the whole venue. The bean-validation annotations check the shape of
 * the request; {@link #seats()} checks the rules that span several sections.
 */
public record VenueLayout(@NotEmpty @Size(max = 50) List<@Valid Section> sections) {

	/** Upper bound on seats per venue, so one request can't create an unbounded number of rows. */
	public static final int MAX_SEATS = 20_000;

	public record Section(
			@NotBlank @Size(max = 50) String name,
			@NotEmpty @Size(max = 200) List<@Valid Row> rows) {
	}

	public record Row(
			@NotBlank @Pattern(regexp = "[A-Za-z0-9]{1,8}", message = "must be 1-8 letters or digits") String label,
			@Min(1) @Max(500) int seats) {
	}

	/** One seat of the layout, ready to be stored in {@code venue_seat}. */
	public record Seat(String seatId, String section, String rowLabel, int seatNumber) {
	}

	/**
	 * Expands the layout into one entry per seat.
	 *
	 * @throws ReservationException with {@link ErrorCode#INVALID_LAYOUT} if two sections share a
	 *         name, a row label is used twice (seat ids would collide), or there are more than
	 *         {@link #MAX_SEATS} seats
	 */
	public List<Seat> seats() {
		Set<String> sectionNames = new HashSet<>();
		Set<String> rowLabels = new HashSet<>();
		List<Seat> seats = new ArrayList<>();
		for (Section section : sections) {
			if (!sectionNames.add(section.name())) {
				throw invalid("duplicate section name '" + section.name() + "'");
			}
			for (Row row : section.rows()) {
				if (!rowLabels.add(row.label())) {
					throw invalid("row label '" + row.label() + "' is used more than once; row labels must be unique across the venue");
				}
				for (int n = 1; n <= row.seats(); n++) {
					seats.add(new Seat(row.label() + "-" + n, section.name(), row.label(), n));
				}
				if (seats.size() > MAX_SEATS) {
					throw invalid("a venue can have at most " + MAX_SEATS + " seats");
				}
			}
		}
		return seats;
	}

	private static ReservationException invalid(String detail) {
		return new ReservationException(ErrorCode.INVALID_LAYOUT, detail);
	}
}
