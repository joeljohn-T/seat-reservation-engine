package io.seatengine.service;

import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.Event;
import io.seatengine.domain.EventSeat;
import io.seatengine.domain.EventStatus;
import io.seatengine.domain.ReservationException;
import io.seatengine.domain.SeatCounts;
import io.seatengine.persistence.EventRepository;
import io.seatengine.persistence.EventSeatRepository;
import io.seatengine.persistence.VenueRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Creates events and serves event details and seat maps. */
@Service
public class EventService {

	/** An event together with how many of its seats are in each status. */
	public record EventDetails(Event event, SeatCounts seatCounts) {
	}

	private final VenueRepository venues;
	private final EventRepository events;
	private final EventSeatRepository eventSeats;

	public EventService(VenueRepository venues, EventRepository events, EventSeatRepository eventSeats) {
		this.venues = venues;
		this.events = events;
		this.eventSeats = eventSeats;
	}

	/**
	 * Creates an event and one AVAILABLE seat row per venue seat, in one transaction.
	 * Every section of the venue must have exactly one price.
	 *
	 * @throws ReservationException {@code VENUE_NOT_FOUND}, {@code MISSING_SECTION_PRICE} or {@code UNKNOWN_SECTION}
	 */
	@Transactional
	public EventDetails createEvent(UUID venueId, String name, Instant startsAt, EventStatus status,
			Map<String, Integer> sectionPrices) {
		if (!venues.exists(venueId)) {
			throw new ReservationException(ErrorCode.VENUE_NOT_FOUND, "venue " + venueId + " does not exist");
		}
		Set<String> venueSections = venues.findSectionNames(venueId);
		Set<String> missing = new TreeSet<>(venueSections);
		missing.removeAll(sectionPrices.keySet());
		if (!missing.isEmpty()) {
			throw new ReservationException(ErrorCode.MISSING_SECTION_PRICE, "no price given for sections " + missing);
		}
		Set<String> unknown = new TreeSet<>(sectionPrices.keySet());
		unknown.removeAll(venueSections);
		if (!unknown.isEmpty()) {
			throw new ReservationException(ErrorCode.UNKNOWN_SECTION, "venue has no sections " + unknown);
		}

		Event event = new Event(UUID.randomUUID(), venueId, name, startsAt, status);
		events.insert(event);
		int seatCount = eventSeats.createSeatsFromVenue(event.id(), venueId, sectionPrices);
		return new EventDetails(event, new SeatCounts(seatCount, 0, 0));
	}

	/**
	 * Returns the event and its live seat counts, read straight from Postgres.
	 *
	 * @throws ReservationException {@code EVENT_NOT_FOUND}
	 */
	@Transactional(readOnly = true)
	public EventDetails getEvent(UUID eventId) {
		Event event = requireEvent(eventId);
		return new EventDetails(event, eventSeats.countByStatus(eventId));
	}

	/**
	 * Returns the status of every seat of the event. Not cached yet (the Redis cache arrives
	 * in Phase 6); the hold path never relies on this view either way.
	 *
	 * @throws ReservationException {@code EVENT_NOT_FOUND}
	 */
	@Transactional(readOnly = true)
	public List<EventSeat> getSeatMap(UUID eventId) {
		requireEvent(eventId);
		return eventSeats.findSeatMap(eventId);
	}

	private Event requireEvent(UUID eventId) {
		return events.findById(eventId)
				.orElseThrow(() -> new ReservationException(ErrorCode.EVENT_NOT_FOUND, "event " + eventId + " does not exist"));
	}
}
