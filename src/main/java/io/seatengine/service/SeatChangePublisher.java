package io.seatengine.service;

import io.seatengine.domain.SeatChangeMessage;
import io.seatengine.domain.SeatStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

/**
 * Announces seat changes to every browser watching the event, on every app instance.
 *
 * <h2>Why Redis Pub/Sub</h2>
 * A browser's stream is connected to one instance, but the change it needs to see may happen
 * on another (the load balancer sent the other user's request there). So a change is not sent
 * to local clients directly: it is published on the Redis channel {@value #CHANNEL}, every
 * instance is subscribed to that channel ({@link io.seatengine.config.SeatStreamConfig}), and
 * each one forwards the message to its own clients. That includes the instance that published
 * it, which is why it doesn't also deliver locally: each client gets every change exactly once.
 *
 * <h2>Only after commit, and never fatal</h2>
 * Callers publish only after the transaction that made the change has committed, so browsers
 * never see a change that was rolled back. Publishing never throws: the change has already
 * happened, and a failed notification must not turn a successful request into an error. If Redis
 * is down, the message goes to this instance's clients only, and the others catch up when they
 * reload the seat map (on reconnect, on reset, and periodically).
 *
 * <p>The messages are hints, not the source of truth. Two changes to the same seat made by
 * different requests can be published in the opposite order to the one they committed in; the
 * page therefore also reloads the seat map from time to time. Pub/Sub delivers each message at
 * most once and doesn't store it for clients that are offline, which is fine for a live view.
 */
@Component
public class SeatChangePublisher {

	/** The one Redis channel all instances publish to and subscribe to. */
	public static final String CHANNEL = "seat-changes";

	private static final Logger log = LoggerFactory.getLogger(SeatChangePublisher.class);

	private final StringRedisTemplate redis;
	private final JsonMapper json;
	private final SeatStreamRegistry localClients;

	public SeatChangePublisher(StringRedisTemplate redis, JsonMapper json, SeatStreamRegistry localClients) {
		this.redis = redis;
		this.json = json;
		this.localClients = localClients;
	}

	/** Announces that these seats now have {@code status}. Call after the change has committed. */
	public void seatsChanged(UUID eventId, List<String> seatIds, SeatStatus status) {
		if (!seatIds.isEmpty()) {
			publish(SeatChangeMessage.seats(eventId, seatIds, status));
		}
	}

	/** Announces that any seat of the event may have changed (the demo reset). */
	public void reset(UUID eventId) {
		publish(SeatChangeMessage.reset(eventId));
	}

	private void publish(SeatChangeMessage message) {
		try {
			redis.convertAndSend(CHANNEL, json.writeValueAsString(message));
		} catch (RuntimeException e) {
			log.warn("Could not publish seat change for event {}, telling local clients only: {}",
					message.eventId(), e.getMessage());
			try {
				localClients.deliver(message);
			} catch (RuntimeException local) {
				log.warn("Local seat-change delivery failed too: {}", local.getMessage());
			}
		}
	}
}
