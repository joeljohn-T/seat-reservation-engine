package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.domain.SeatChangeMessage;
import io.seatengine.domain.SeatStatus;
import io.seatengine.service.SeatChangePublisher;
import io.seatengine.service.SeatStreamRegistry;
import io.seatengine.support.SseTestClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Live seat updates: GET /api/v1/events/{id}/stream, fed through Redis Pub/Sub. */
class SeatStreamIntegrationTest extends AbstractIntegrationTest {

	private static final Duration WAIT = Duration.ofSeconds(10);

	@LocalServerPort
	private int port;

	@Autowired
	private SeatStreamRegistry registry;

	@Autowired
	private StringRedisTemplate redis;

	@Autowired
	private JsonMapper json;

	private UUID eventId;

	@BeforeEach
	void createEvent() {
		eventId = createEvent(createVenue(1, 10).id()).id();
	}

	@Test
	void holdReleaseConfirmAndCancelAreAllPushedToAConnectedClient() throws Exception {
		try (SseTestClient stream = SseTestClient.connect(port, eventId)) {
			UUID released = holdSeats(eventId, "alice", "R0-1", "R0-2");
			stream.await("seats", change("R0-1", "HELD"), WAIT);

			client.delete().uri("/api/v1/holds/{id}", released).header("X-User-Id", "alice")
					.exchange().expectStatus().isNoContent();
			stream.await("seats", change("R0-2", "AVAILABLE"), WAIT);

			UUID confirmed = holdSeats(eventId, "bob", "R0-5");
			stream.await("seats", change("R0-5", "HELD"), WAIT);
			String bookingId = confirm(confirmed, "bob").expectStatus().isCreated()
					.expectBody(BookingController.BookingResponse.class).returnResult().getResponseBody().id().toString();
			stream.await("seats", change("R0-5", "BOOKED"), WAIT);

			client.post().uri("/api/v1/bookings/{id}/cancel", bookingId).header("X-User-Id", "bob")
					.exchange().expectStatus().isOk();
			stream.await("seats", change("R0-5", "AVAILABLE"), WAIT);
		}
	}

	@Test
	void aMessagePublishedByAnotherInstanceReachesThisInstancesClients() throws Exception {
		try (SseTestClient stream = SseTestClient.connect(port, eventId)) {
			// What another app instance would do after a change: publish on the shared channel.
			String message = json.writeValueAsString(SeatChangeMessage.seats(eventId, List.of("R0-9"), SeatStatus.BOOKED));
			redis.convertAndSend(SeatChangePublisher.CHANNEL, message);

			stream.await("seats", change("R0-9", "BOOKED"), WAIT);
		}
	}

	@Test
	void changesOfOtherEventsAreNotSent() throws Exception {
		UUID otherEvent = createEvent(createVenue(1, 5).id()).id();
		try (SseTestClient stream = SseTestClient.connect(port, eventId)) {
			holdSeats(otherEvent, "carol", "R0-1");
			holdSeats(eventId, "carol", "R0-3");

			// The first seat change this client sees is its own event's, not the other event's R0-1.
			SseTestClient.Event first = stream.await("seats", data -> true, WAIT);
			assertThat(first.data()).contains("\"seatId\":\"R0-3\"");
		}
	}

	@Test
	void unknownEventIs404() throws Exception {
		HttpResponse<Stream<String>> response = SseTestClient.open(port, UUID.randomUUID());
		response.body().close();
		assertThat(response.statusCode()).isEqualTo(404);
	}

	@Test
	void aClientThatDisconnectsIsRemovedAfterTheNextHeartbeat() throws Exception {
		SseTestClient stream = SseTestClient.connect(port, eventId);
		assertThat(registry.openConnections(eventId)).isEqualTo(1);

		stream.close();
		long deadline = System.nanoTime() + WAIT.toNanos();
		while (registry.openConnections(eventId) > 0 && System.nanoTime() < deadline) {
			// Writing to a closed connection fails, sometimes only on the second write.
			registry.heartbeat();
			Thread.sleep(100);
		}
		assertThat(registry.openConnections(eventId)).isZero();
	}

	private static Predicate<String> change(String seatId, String status) {
		return data -> data.contains("{\"seatId\":\"" + seatId + "\",\"status\":\"" + status + "\"}");
	}
}
