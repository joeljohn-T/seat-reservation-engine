package io.seatengine.api;

import io.seatengine.domain.VenueLayout;
import io.seatengine.service.VenueService;
import io.seatengine.service.VenueService.CreatedVenue;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

/**
 * Admin endpoint for creating venues (used for seeding). It only exists when
 * {@code reservation.admin-api.enabled} is true; production turns it off.
 */
@RestController
@ConditionalOnBooleanProperty(name = "reservation.admin-api.enabled", matchIfMissing = true)
@RequestMapping("/api/v1/venues")
public class VenueController {

	public record CreateVenueRequest(@NotBlank @Size(max = 200) String name, @NotNull @Valid VenueLayout layout) {
	}

	public record VenueResponse(UUID id, String name, int seatCount) {
	}

	private final VenueService venueService;

	public VenueController(VenueService venueService) {
		this.venueService = venueService;
	}

	@PostMapping
	public ResponseEntity<VenueResponse> create(@Valid @RequestBody CreateVenueRequest request) {
		CreatedVenue venue = venueService.createVenue(request.name(), request.layout());
		return ResponseEntity.created(URI.create("/api/v1/venues/" + venue.id()))
				.body(new VenueResponse(venue.id(), venue.name(), venue.seatCount()));
	}
}
