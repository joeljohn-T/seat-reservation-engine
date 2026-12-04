package io.seatengine.api;

import io.seatengine.domain.Hold;
import io.seatengine.domain.HoldStatus;
import io.seatengine.domain.HoldSnapshot;
import io.seatengine.api.filter.IdempotencyFilter;
import io.seatengine.service.HoldService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Hold endpoints. The caller is identified by the {@code X-User-Id} header (authentication is
 * out of scope); it is required and must be 1-100 characters.
 */
@RestController
@RequestMapping("/api/v1")
public class HoldController {

	public static final String USER_HEADER = "X-User-Id";
	static final String IDEMPOTENCY_KEY_DOC = "Unique per attempt (a UUID). Retrying with the same key returns the "
			+ "stored response instead of running the request again.";

	public record CreateHoldRequest(@NotNull List<String> seatIds) {
	}

	public record HoldResponse(UUID id, UUID eventId, HoldStatus status, List<String> seatIds, Instant expiresAt,
			long secondsRemaining) {
		static HoldResponse of(HoldSnapshot snapshot) {
			Hold hold = snapshot.hold();
			return new HoldResponse(hold.id(), hold.eventId(), hold.effectiveStatus(snapshot.now()), hold.seatIds(),
					hold.expiresAt(), hold.secondsRemaining(snapshot.now()));
		}
	}

	private final HoldService holdService;

	public HoldController(HoldService holdService) {
		this.holdService = holdService;
	}

	/**
	 * Holds all the seats or none. 201 with the hold; 409 if a seat is taken; 429 if the user is
	 * over their rate limit. The Idempotency-Key header is enforced by
	 * {@link io.seatengine.api.filter.IdempotencyFilter}; it is declared here for the API docs.
	 */
	@PostMapping("/events/{eventId}/holds")
	@Parameter(in = ParameterIn.HEADER, name = IdempotencyFilter.HEADER, required = true, description = IDEMPOTENCY_KEY_DOC)
	public ResponseEntity<HoldResponse> create(@PathVariable UUID eventId,
			@RequestHeader(USER_HEADER) @NotBlank @Size(max = 100) String userId,
			@Valid @RequestBody CreateHoldRequest request) {
		HoldSnapshot hold = holdService.createHold(eventId, userId, request.seatIds());
		return ResponseEntity.created(URI.create("/api/v1/holds/" + hold.hold().id())).body(HoldResponse.of(hold));
	}

	@GetMapping("/holds/{holdId}")
	public HoldResponse get(@PathVariable UUID holdId,
			@RequestHeader(USER_HEADER) @NotBlank @Size(max = 100) String userId) {
		return HoldResponse.of(holdService.getHold(holdId, userId));
	}

	@DeleteMapping("/holds/{holdId}")
	public ResponseEntity<Void> release(@PathVariable UUID holdId,
			@RequestHeader(USER_HEADER) @NotBlank @Size(max = 100) String userId) {
		holdService.releaseHold(holdId, userId);
		return ResponseEntity.noContent().build();
	}
}
