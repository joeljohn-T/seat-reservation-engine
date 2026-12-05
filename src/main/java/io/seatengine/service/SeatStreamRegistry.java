package io.seatengine.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.ReservationException;
import io.seatengine.domain.SeatChangeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The browsers connected to this instance for live seat updates (Server-Sent Events), grouped by
 * event, and the code that writes to them.
 *
 * <p>An open stream is an {@link SseEmitter}: the HTTP response stays open and the server writes
 * {@code event: ...} blocks into it whenever something changes. While it is open it holds no
 * request thread (Spring MVC async) and no database connection, so hundreds of them are cheap.
 *
 * <p><b>Why it is thread-safe:</b> clients are added and removed by
 * {@link ConcurrentHashMap#compute} / {@link ConcurrentHashMap#computeIfPresent}, which are atomic
 * per event, so a client connecting and the last client of the same event leaving can't lose
 * each other. Each client is removed (and the counter decremented) at most once, guarded by an
 * {@link AtomicBoolean}, however many of "completed", "timed out", "error" and "send failed"
 * happen to it. The connection cap is enforced with a compare-and-set loop on the counter, so
 * two requests can't both take the last free slot. Spring's {@code SseEmitter.send} uses its own
 * lock, so a heartbeat and a seat update may write to the same client at the same time.
 */
@Component
public class SeatStreamRegistry {

	private static final Logger log = LoggerFactory.getLogger(SeatStreamRegistry.class);
	/** EventSource reconnects this long after a dropped connection. */
	private static final long RECONNECT_MILLIS = 3000;

	private final ConcurrentHashMap<UUID, Set<Client>> clientsByEvent = new ConcurrentHashMap<>();
	private final AtomicInteger open = new AtomicInteger();
	private final JsonMapper json;
	private final int maxConnections;
	private final Duration timeout;

	@Autowired
	public SeatStreamRegistry(JsonMapper json, ReservationProperties properties, MeterRegistry meters) {
		this(json, properties.stream().maxConnections(), properties.stream().timeout());
		Gauge.builder("seat.stream.connections", open, AtomicInteger::get)
				.description("Open live seat-update streams on this instance")
				.register(meters);
	}

	SeatStreamRegistry(JsonMapper json, int maxConnections, Duration timeout) {
		this.json = json;
		this.maxConnections = maxConnections;
		this.timeout = timeout;
	}

	/**
	 * Opens a stream for one event. The first thing sent is a {@code ready} event; the browser
	 * answers it by (re)loading the seat map, which is also how it catches up after a reconnect,
	 * since updates sent while it was disconnected are not replayed.
	 *
	 * @throws ReservationException {@code CONTENTION} (503) if this instance already has
	 *         {@code reservation.stream.max-connections} open streams
	 */
	public SseEmitter open(UUID eventId) {
		takeSlot();
		SseEmitter emitter = new SseEmitter(timeout.toMillis());
		Client client = new Client(eventId, emitter);
		clientsByEvent.compute(eventId, (id, clients) -> {
			Set<Client> set = clients != null ? clients : ConcurrentHashMap.newKeySet();
			set.add(client);
			return set;
		});
		emitter.onCompletion(client::remove);
		emitter.onTimeout(client::remove);
		emitter.onError(error -> client.remove());
		client.send(SseEmitter.event().name("ready").reconnectTime(RECONNECT_MILLIS).data("{}"));
		return emitter;
	}

	/** Sends a change to every client of its event on this instance. */
	public void deliver(SeatChangeMessage message) {
		Set<Client> clients = clientsByEvent.get(message.eventId());
		if (clients == null || clients.isEmpty()) {
			return;
		}
		String name = message.type() == SeatChangeMessage.Type.SEATS ? "seats" : "reset";
		String data = message.type() == SeatChangeMessage.Type.SEATS ? json.writeValueAsString(message.seats()) : "{}";
		for (Client client : clients) {
			// A new builder per client: a builder is changed by being sent, so it can't be reused.
			client.send(SseEmitter.event().name(name).data(data));
		}
	}

	/**
	 * Writes an SSE comment to every open stream. Proxies close HTTP connections that stay
	 * silent too long; the comment keeps them open, and a failed write is how a client that went
	 * away without closing the connection gets noticed and removed.
	 */
	@Scheduled(fixedRateString = "${reservation.stream.heartbeat-interval}")
	public void heartbeat() {
		clientsByEvent.values().forEach(clients -> clients.forEach(c -> c.send(SseEmitter.event().comment("hb"))));
	}

	/** Open streams on this instance. */
	public int openConnections() {
		return open.get();
	}

	/** Open streams on this instance for one event. */
	public int openConnections(UUID eventId) {
		Set<Client> clients = clientsByEvent.get(eventId);
		return clients == null ? 0 : clients.size();
	}

	/**
	 * Ends every stream when the application shuts down, so graceful shutdown doesn't wait for
	 * them (they would otherwise stay open until their timeout). Browsers reconnect, to another
	 * instance or to this one once it is back.
	 */
	@EventListener(ContextClosedEvent.class)
	public void closeAll() {
		clientsByEvent.values().forEach(clients -> clients.forEach(c -> c.emitter.complete()));
	}

	private void takeSlot() {
		while (true) {
			int current = open.get();
			if (current >= maxConnections) {
				throw new ReservationException(ErrorCode.CONTENTION,
						"too many live connections on this server, please retry", Map.of(), Duration.ofSeconds(5));
			}
			if (open.compareAndSet(current, current + 1)) {
				return;
			}
		}
	}

	/** One browser's stream. */
	private final class Client {

		private final UUID eventId;
		private final SseEmitter emitter;
		private final AtomicBoolean removed = new AtomicBoolean();

		Client(UUID eventId, SseEmitter emitter) {
			this.eventId = eventId;
			this.emitter = emitter;
		}

		void send(SseEmitter.SseEventBuilder event) {
			try {
				emitter.send(event);
			} catch (IOException | IllegalStateException e) {
				// The client went away (or the emitter already ended): drop it.
				log.debug("Dropping seat stream for event {}: {}", eventId, e.getMessage());
				remove();
				emitter.completeWithError(e);
			}
		}

		void remove() {
			if (!removed.compareAndSet(false, true)) {
				return;
			}
			clientsByEvent.computeIfPresent(eventId, (id, clients) -> {
				clients.remove(this);
				return clients.isEmpty() ? null : clients;
			});
			open.decrementAndGet();
		}
	}
}
