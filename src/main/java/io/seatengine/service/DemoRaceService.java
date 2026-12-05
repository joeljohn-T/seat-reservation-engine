package io.seatengine.service;

import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.ReservationException;
import io.seatengine.infra.InternalRequests;
import io.seatengine.persistence.EventSeatRepository;
import io.seatengine.strategy.SeatHoldStrategies;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The "race demo": many different users try to hold the same seat at the same instant.
 *
 * <p>It sends real HTTP requests to this server's own {@code POST /api/v1/events/{id}/holds},
 * so they go through everything a browser's request goes through (rate limit, idempotency,
 * the active strategy). Each request has its own user id and Idempotency-Key. Every request is
 * prepared first and waits on one {@link CountDownLatch}; opening the latch releases them all at
 * once. Doing this on the server, rather than with 50 {@code fetch()} calls in the browser,
 * makes the race real: browsers send at most a few requests to one host at a time.
 *
 * <p>The winner's hold is left in place, so the seat turns HELD on everyone's screen, and it
 * expires like any other hold.
 */
@Service
public class DemoRaceService {

	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

	private final DemoService demo;
	private final EventSeatRepository eventSeats;
	private final SeatHoldStrategies strategies;
	private final InternalRequests internal;
	private final JsonMapper json;
	private final HttpClient http;
	private volatile int port;

	public DemoRaceService(DemoService demo, EventSeatRepository eventSeats, SeatHoldStrategies strategies,
			InternalRequests internal, JsonMapper json) {
		this.demo = demo;
		this.eventSeats = eventSeats;
		this.strategies = strategies;
		this.internal = internal;
		this.json = json;
		this.http = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_1_1)
				.connectTimeout(Duration.ofSeconds(5))
				.executor(Executors.newVirtualThreadPerTaskExecutor())
				.build();
	}

	/** Where to send the requests: this server's own port, known once the web server has started. */
	@EventListener
	void onWebServerStarted(WebServerInitializedEvent event) {
		this.port = event.getWebServer().getPort();
	}

	/** Outcome of one race. Latencies are what each request took, measured from the latch opening. */
	public record RaceResult(UUID eventId, String seatId, String strategy, int requests, int succeeded,
			int conflicts, Map<String, Integer> otherErrors, String winner, Latency latencyMs) {
	}

	public record Latency(long min, long p50, long p95, long max) {
	}

	private record Attempt(String userId, int status, String code, long millis) {
	}

	/**
	 * Picks a random free seat of the demo event and sends {@code reservation.demo.race-size}
	 * hold requests for it at the same moment.
	 *
	 * @throws ReservationException {@code SEAT_UNAVAILABLE} if the demo event has no free seat
	 */
	public RaceResult race() throws InterruptedException {
		UUID eventId = demo.demoEventId();
		List<String> free = eventSeats.findAvailableSeatIds(eventId);
		if (free.isEmpty()) {
			throw new ReservationException(ErrorCode.SEAT_UNAVAILABLE,
					"no free seat left to race for; wait for holds to expire or for the demo to reset");
		}
		String seatId = free.get(ThreadLocalRandom.current().nextInt(free.size()));
		int size = demo.settings().raceSize();
		String raceId = UUID.randomUUID().toString().substring(0, 6);
		URI uri = URI.create("http://127.0.0.1:" + port + "/api/v1/events/" + eventId + "/holds");
		String body = json.writeValueAsString(Map.of("seatIds", List.of(seatId)));

		CountDownLatch start = new CountDownLatch(1);
		List<Attempt> attempts = new ArrayList<>(size);
		try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<Attempt>> futures = new ArrayList<>(size);
			for (int i = 0; i < size; i++) {
				String userId = "race-" + raceId + "-" + i;
				HttpRequest request = HttpRequest.newBuilder(uri)
						.timeout(REQUEST_TIMEOUT)
						.header("Content-Type", "application/json")
						.header("X-User-Id", userId)
						.header("Idempotency-Key", UUID.randomUUID().toString())
						.header(InternalRequests.HEADER, internal.token())
						.POST(HttpRequest.BodyPublishers.ofString(body))
						.build();
				futures.add(threads.submit(() -> {
					start.await();
					return send(userId, request);
				}));
			}
			start.countDown();
			for (Future<Attempt> future : futures) {
				attempts.add(getQuietly(future));
			}
		}
		return summarize(eventId, seatId, attempts);
	}

	private Attempt send(String userId, HttpRequest request) {
		long started = System.nanoTime();
		try {
			HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
			long millis = (System.nanoTime() - started) / 1_000_000;
			return new Attempt(userId, response.statusCode(), codeOf(response), millis);
		} catch (IOException e) {
			return new Attempt(userId, 0, "REQUEST_FAILED", (System.nanoTime() - started) / 1_000_000);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return new Attempt(userId, 0, "INTERRUPTED", (System.nanoTime() - started) / 1_000_000);
		}
	}

	private String codeOf(HttpResponse<String> response) {
		if (response.statusCode() == 201) {
			return "HELD";
		}
		try {
			JsonNode node = json.readTree(response.body());
			JsonNode code = node.get("code");
			return code != null ? code.asString() : "HTTP_" + response.statusCode();
		} catch (RuntimeException e) {
			return "HTTP_" + response.statusCode();
		}
	}

	private static Attempt getQuietly(Future<Attempt> future) throws InterruptedException {
		try {
			return future.get();
		} catch (ExecutionException e) {
			return new Attempt("unknown", 0, "REQUEST_FAILED", 0);
		}
	}

	private RaceResult summarize(UUID eventId, String seatId, List<Attempt> attempts) {
		int succeeded = 0;
		int conflicts = 0;
		String winner = null;
		Map<String, Integer> otherErrors = new TreeMap<>();
		for (Attempt a : attempts) {
			if (a.status() == 201) {
				succeeded++;
				winner = a.userId();
			} else if ("SEAT_UNAVAILABLE".equals(a.code())) {
				conflicts++;
			} else {
				otherErrors.merge(a.code(), 1, Integer::sum);
			}
		}
		long[] millis = attempts.stream().mapToLong(Attempt::millis).sorted().toArray();
		Latency latency = new Latency(millis[0], percentile(millis, 50), percentile(millis, 95), millis[millis.length - 1]);
		return new RaceResult(eventId, seatId, strategies.active().name(), attempts.size(), succeeded, conflicts,
				otherErrors, winner, latency);
	}

	/** Nearest-rank percentile of sorted values. */
	static long percentile(long[] sorted, int p) {
		int rank = (int) Math.ceil(p / 100.0 * sorted.length);
		return sorted[Math.max(0, rank - 1)];
	}
}
