package io.seatengine.config;

import io.seatengine.domain.SeatChangeMessage;
import io.seatengine.service.SeatChangePublisher;
import io.seatengine.service.SeatStreamRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * Subscribes this instance to the seat-change channel, so it can forward changes made on any
 * instance to its own browsers (see {@link SeatChangePublisher}).
 *
 * <p>The listener container keeps one Redis connection in subscribe mode. If Redis goes away,
 * it keeps trying to subscribe again in the background (every 5 seconds by default); meanwhile
 * the page still works, it just stops updating live until the subscription is back.
 *
 * <p>Messages are handed to the listener <b>one at a time, in the order Redis sent them</b>: the
 * dispatch executor has a single thread and a FIFO queue. The container's default would start a
 * new thread per message, and then "seat held" and "seat released" for the same seat could
 * reach the browser in the wrong order. Queueing (rather than blocking) also keeps Redis'
 * network thread free while a message is written to the browsers.
 */
@Configuration(proxyBeanMethods = false)
public class SeatStreamConfig {

	private static final Logger log = LoggerFactory.getLogger(SeatStreamConfig.class);

	@Bean
	RedisMessageListenerContainer seatChangeListenerContainer(RedisConnectionFactory connectionFactory,
			SeatStreamRegistry registry, JsonMapper json) {
		RedisMessageListenerContainer container = new RedisMessageListenerContainer();
		container.setConnectionFactory(connectionFactory);
		// One daemon thread with a FIFO queue. Not a Spring bean on purpose: an Executor bean would
		// make Spring Boot skip its own default task executor. Daemon, so it never delays shutdown.
		container.setTaskExecutor(Executors.newSingleThreadExecutor(
				Thread.ofPlatform().name("seat-changes").daemon().factory()));
		container.addMessageListener((message, pattern) -> {
			try {
				String body = new String(message.getBody(), StandardCharsets.UTF_8);
				registry.deliver(json.readValue(body, SeatChangeMessage.class));
			} catch (RuntimeException e) {
				log.warn("Ignoring a seat-change message that could not be delivered: {}", e.getMessage());
			}
		}, new ChannelTopic(SeatChangePublisher.CHANNEL));
		return container;
	}
}
