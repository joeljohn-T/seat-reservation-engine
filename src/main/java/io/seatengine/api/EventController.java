package io.seatengine.api;

import io.seatengine.domain.Event;
import io.seatengine.domain.EventSeat;
import io.seatengine.domain.EventStatus;
import io.seatengine.domain.SeatCounts;
import io.seatengine.service.EventService;
import io.seatengine.service.EventService.EventDetails;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Event creation, event details and the seat map. */
@RestController
@RequestMapping("/api/v1/events")
public class EventController {

	/**
	 * {@code status} is optional and defaults to ON_SALE: there is no endpoint to change an
	 * event's status, so seeded events must be sellable from the start.
	 */
	public record CreateEventRequest(
			@NotNull UUID venueId,
			@NotBlank @Size(max = 200) String name,
			@NotNull Instant startsAt,
			EventStatus status,
			@NotEmpty Map<@NotBlank String, @NotNull @PositiveOrZero Integer> sectionPrices) {
	}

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

	@PostMapping
	public ResponseEntity<EventResponse> create(@Valid @RequestBody CreateEventRequest request) {
		EventStatus status = request.status() == null ? EventStatus.ON_SALE : request.status();
		EventDetails details = eventService.createEvent(
				request.venueId(), request.name(), request.startsAt(), status, request.sectionPrices());
		return ResponseEntity.created(URI.create("/api/v1/events/" + details.event().id()))
				.body(EventResponse.of(details));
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
