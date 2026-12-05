package io.seatengine.api;

import io.seatengine.domain.Event;
import io.seatengine.domain.EventSeat;
import io.seatengine.domain.EventStatus;
import io.seatengine.domain.SeatCounts;
import io.seatengine.service.EventService;
import io.seatengine.service.EventService.EventDetails;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Event details and the seat map. (Creating events: {@link EventAdminController}.) */
@RestController
@RequestMapping("/api/v1/events")
public class EventController {

	public record SeatCountsResponse(int available, int held, int booked, int total) {
		static SeatCountsResponse of(SeatCounts counts) {
			return new SeatCountsResponse(counts.available(), counts.held(), counts.booked(), counts.total());
		}
	}

	public record EventResponse(UUID id, UUID venueId, String name, Instant startsAt, EventStatus status,
			SeatCountsResponse seats) {
		static EventResponse of(EventDetails details) {
			Event e = details.event();
			return new EventResponse(e.id(), e.venueId(), e.name(), e.startsAt(), e.status(),
					SeatCountsResponse.of(details.seatCounts()));
		}
	}

	public record SeatMapResponse(UUID eventId, List<EventSeat> seats) {
	}

	private final EventService eventService;

	public EventController(EventService eventService) {
		this.eventService = eventService;
	}

	@GetMapping("/{eventId}")
	public EventResponse get(@PathVariable UUID eventId) {
		return EventResponse.of(eventService.getEvent(eventId));
	}

	@GetMapping("/{eventId}/seats")
	public SeatMapResponse seats(@PathVariable UUID eventId) {
		return new SeatMapResponse(eventId, eventService.getSeatMap(eventId));
	}
}
