package io.seatengine.api;

import io.seatengine.api.EventController.EventResponse;
import io.seatengine.domain.EventStatus;
import io.seatengine.service.EventService;
import io.seatengine.service.EventService.EventDetails;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Admin endpoint for creating events (used for seeding). It only exists when
 * {@code reservation.admin-api.enabled} is true; production turns it off, and then the path
 * answers 404 and Swagger doesn't list it.
 */
@RestController
@ConditionalOnBooleanProperty(name = "reservation.admin-api.enabled", matchIfMissing = true)
public class EventAdminController {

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

	private final EventService eventService;

	public EventAdminController(EventService eventService) {
		this.eventService = eventService;
	}

	@PostMapping("/api/v1/events")
	public ResponseEntity<EventResponse> create(@Valid @RequestBody CreateEventRequest request) {
		EventStatus status = request.status() == null ? EventStatus.ON_SALE : request.status();
		EventDetails details = eventService.createEvent(
				request.venueId(), request.name(), request.startsAt(), status, request.sectionPrices());
		return ResponseEntity.created(URI.create("/api/v1/events/" + details.event().id()))
				.body(EventResponse.of(details));
	}
}
