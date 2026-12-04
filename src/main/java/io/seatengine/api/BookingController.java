package io.seatengine.api;

import io.seatengine.domain.Booking;
import io.seatengine.domain.BookingStatus;
import io.seatengine.api.filter.IdempotencyFilter;
import io.seatengine.service.BookingService;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.seatengine.api.HoldController.IDEMPOTENCY_KEY_DOC;
import static io.seatengine.api.HoldController.USER_HEADER;

/** Confirm a hold into a booking, read a booking, cancel it. The caller is the {@code X-User-Id} header. */
@RestController
@RequestMapping("/api/v1")
public class BookingController {

	public record BookingResponse(UUID id, UUID holdId, UUID eventId, BookingStatus status, List<String> seatIds,
			long totalCents, Instant createdAt) {
		static BookingResponse of(Booking booking) {
			return new BookingResponse(booking.id(), booking.holdId(), booking.eventId(), booking.status(),
					booking.seatIds(), booking.totalCents(), booking.createdAt());
		}
	}

	private final BookingService bookingService;

	public BookingController(BookingService bookingService) {
		this.bookingService = bookingService;
	}

	/**
	 * Pays (mock) and books. 201 with the booking; 402 payment declined; 409/410 hold no longer usable.
	 * A retry with the same Idempotency-Key gets the stored response and is never charged again.
	 */
	@PostMapping("/holds/{holdId}/confirm")
	@Parameter(in = ParameterIn.HEADER, name = IdempotencyFilter.HEADER, required = true, description = IDEMPOTENCY_KEY_DOC)
	public ResponseEntity<BookingResponse> confirm(@PathVariable UUID holdId,
			@RequestHeader(USER_HEADER) @NotBlank @Size(max = 100) String userId) {
		Booking booking = bookingService.confirm(holdId, userId);
		return ResponseEntity.created(URI.create("/api/v1/bookings/" + booking.id())).body(BookingResponse.of(booking));
	}

	@GetMapping("/bookings/{bookingId}")
	public BookingResponse get(@PathVariable UUID bookingId,
			@RequestHeader(USER_HEADER) @NotBlank @Size(max = 100) String userId) {
		return BookingResponse.of(bookingService.getBooking(bookingId, userId));
	}

	/** Cancels the booking; its seats become AVAILABLE again. Repeating it returns the cancelled booking. */
	@PostMapping("/bookings/{bookingId}/cancel")
	public BookingResponse cancel(@PathVariable UUID bookingId,
			@RequestHeader(USER_HEADER) @NotBlank @Size(max = 100) String userId) {
		return BookingResponse.of(bookingService.cancel(bookingId, userId));
	}
}
