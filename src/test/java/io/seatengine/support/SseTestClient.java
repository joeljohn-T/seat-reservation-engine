package io.seatengine.support;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * A minimal Server-Sent Events client for tests: connects to a seat stream, parses the
 * {@code event:} / {@code data:} blocks on a background thread, and lets the test wait for a
 * specific event.
 */
public final class SseTestClient implements AutoCloseable {

	/** One SSE event. Comments (heartbeats) are skipped. */
	public record Event(String name, String data) {
	}

	private final BlockingQueue<Event> events = new LinkedBlockingQueue<>();
	private final Stream<String> lines;
	private final Thread reader;

	private SseTestClient(Stream<String> lines) {
		this.lines = lines;
		this.reader = Thread.ofVirtual().start(this::read);
	}

	/**
	 * Opens the stream of an event and waits for its {@code ready} event.
	 *
	 * @throws AssertionError if the server doesn't answer 200
	 */
	public static SseTestClient connect(int port, UUID eventId) throws Exception {
		HttpResponse<Stream<String>> response = open(port, eventId);
		if (response.statusCode() != 200) {
			response.body().close();
			throw new AssertionError("stream answered " + response.statusCode());
		}
		SseTestClient client = new SseTestClient(response.body());
		client.await("ready", data -> true, Duration.ofSeconds(10));
		return client;
	}

	/** Opens the stream without waiting for anything; the caller checks the status. */
	public static HttpResponse<Stream<String>> open(int port, UUID eventId) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create(
				"http://localhost:" + port + "/api/v1/events/" + eventId + "/stream")).GET().build();
		return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofLines());
	}

	/**
	 * Waits for the next event called {@code name} whose data matches, skipping any others.
	 *
	 * @throws AssertionError if none arrives within {@code timeout}
	 */
	public Event await(String name, Predicate<String> data, Duration timeout) throws InterruptedException {
		long deadline = System.nanoTime() + timeout.toNanos();
		while (true) {
			long left = deadline - System.nanoTime();
			Event event = left > 0 ? events.poll(left, TimeUnit.NANOSECONDS) : null;
			if (event == null) {
				throw new AssertionError("no '" + name + "' event within " + timeout);
			}
			if (event.name().equals(name) && data.test(event.data())) {
				return event;
			}
		}
	}

	private void read() {
		String name = "message";
		StringBuilder data = new StringBuilder();
		try {
			for (String line : (Iterable<String>) lines::iterator) {
				if (line.isEmpty()) {
					if (!data.isEmpty()) {
						events.add(new Event(name, data.toString()));
					}
					name = "message";
					data.setLength(0);
				} else if (line.startsWith("event:")) {
					name = line.substring(6).trim();
				} else if (line.startsWith("data:")) {
					data.append(line.substring(5));
				}
			}
		} catch (RuntimeException e) {
			// The stream was closed by the test or the server.
		}
	}

	@Override
	public void close() {
		lines.close();
		reader.interrupt();
	}
}
