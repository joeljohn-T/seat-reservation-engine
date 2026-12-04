package io.seatengine.service;

import io.seatengine.domain.VenueLayout;
import io.seatengine.persistence.VenueRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** Creates venues and their seat layouts. */
@Service
public class VenueService {

	/** Result of creating a venue. */
	public record CreatedVenue(UUID id, String name, int seatCount) {
	}

	private final VenueRepository venues;

	public VenueService(VenueRepository venues) {
		this.venues = venues;
	}

	/**
	 * Creates a venue and all its seats in one transaction, so a failure never leaves a venue
	 * with half a layout.
	 *
	 * @throws io.seatengine.domain.ReservationException with {@code INVALID_LAYOUT} if the layout breaks a rule
	 */
	@Transactional
	public CreatedVenue createVenue(String name, VenueLayout layout) {
		List<VenueLayout.Seat> seats = layout.seats();
		UUID id = UUID.randomUUID();
		venues.insert(id, name);
		venues.insertSeats(id, seats);
		return new CreatedVenue(id, name, seats.size());
	}
}
