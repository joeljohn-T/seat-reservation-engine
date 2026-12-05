package io.seatengine.api;

import io.seatengine.service.EventService;
import io.seatengine.service.SeatStreamRegistry;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

/**
 * Live seat updates as Server-Sent Events. The stream sends:
 * <ul>
 *   <li>{@code event: ready} once, right after connecting (load the seat map now);</li>
 *   <li>{@code event: seats} with {@code [{"seatId":"A-1","status":"HELD"}, ...]} whenever seats
 *       are held, released, expired, booked or cancelled;</li>
 *   <li>{@code event: reset} when the demo event was reset (reload the seat map);</li>
 *   <li>a comment line every 15 seconds, to keep the connection open.</li>
 * </ul>
 * SSE rather than WebSockets: updates only flow from server to browser, SSE is plain HTTP (works
 * through any proxy), and the browser's {@code EventSource} reconnects on its own.
 */
@RestController
public class SeatStreamController {

	private final EventService events;
	private final SeatStreamRegistry streams;

	public SeatStreamController(EventService events, SeatStreamRegistry streams) {
		this.events = events;
		this.streams = streams;
	}

	/** 404 EVENT_NOT_FOUND for an unknown event; 503 CONTENTION when this server has too many open streams. */
	@GetMapping(path = "/api/v1/events/{eventId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public SseEmitter stream(@PathVariable UUID eventId) {
		events.requireEvent(eventId);
		return streams.open(eventId);
	}
}
