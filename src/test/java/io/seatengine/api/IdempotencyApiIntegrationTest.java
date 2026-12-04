package io.seatengine.api;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.domain.RequestFingerprint;
import io.seatengine.service.IdempotencyService;
import io.seatengine.support.ApiReply;
import io.seatengine.support.ScriptedPaymentGateway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The Idempotency-Key header on POST holds and POST confirm. */
class IdempotencyApiIntegrationTest extends AbstractIntegrationTest {

	@Autowired
	private ScriptedPaymentGateway payments;

	@Autowired
	private IdempotencyService idempotency;

	private final ExecutorService background = Executors.newCachedThreadPool();

	private UUID eventId;

	@BeforeEach
	void setUp() {
		payments.reset();
		eventId = createEvent(createVenue(2, 10).id()).id();
	}

	@AfterEach
	void stopBackground() {
		background.shutdownNow();
	}

	@Test
	void holdAndConfirmRequireTheHeader() {
		ApiReply hold = ApiReply.of(client.post().uri("/api/v1/events/{id}/holds", eventId)
				.header("X-User-Id", "idem-a")
				.contentType(MediaType.APPLICATION_JSON)
				.body(seats("R0-1"))
				.exchange());
		assertThat(hold.status()).isEqualTo(400);
		assertThat(hold.code()).isEqualTo("MISSING_HEADER");
		assertThat(hold.body()).containsEntry("header", "Idempotency-Key");
		assertThat(seatStatus(eventId, "R0-1")).isEqualTo("AVAILABLE");

		UUID holdId = holdSeats(eventId, "idem-a", "R0-1");
		ApiReply confirm = ApiReply.of(client.post().uri("/api/v1/holds/{id}/confirm", holdId)
				.header("X-User-Id", "idem-a")
				.exchange());
		assertThat(confirm.status()).isEqualTo(400);
		assertThat(confirm.code()).isEqualTo("MISSING_HEADER");
		assertThat(payments.chargesFor(holdId)).isZero();
	}

	@Test
	void rejectsAKeyLongerThan255Characters() {
		ApiReply reply = ApiReply.of(postHold("idem-b", "k".repeat(256), seats("R0-2")));

		assertThat(reply.status()).isEqualTo(400);
		assertThat(reply.code()).isEqualTo("INVALID_IDEMPOTENCY_KEY");
	}

	@Test
	void retryWithTheSameKeyReturnsTheStoredResponseAndCreatesNothing() {
		String key = newKey();

		ApiReply first = ApiReply.of(postHold("idem-c", key, seats("R0-3")));
		ApiReply retry = ApiReply.of(postHold("idem-c", key, seats("R0-3")));

		assertThat(first.status()).isEqualTo(201);
		assertThat(first.replayed()).isFalse();
		assertThat(retry.replayed()).isTrue();
		assertThat(retry.sameAs(first)).as("replay %s equals original %s", retry, first).isTrue();
		assertThat(retry.location()).isEqualTo("/api/v1/holds/" + first.id());
		assertThat(holdCount("idem-c")).isEqualTo(1);
	}

	@Test
	void sameKeyForADifferentRequestIs422() {
		String key = newKey();
		ApiReply hold = ApiReply.of(postHold("idem-d", key, seats("R0-4")));

		ApiReply otherSeats = ApiReply.of(postHold("idem-d", key, seats("R0-5")));
		ApiReply otherEndpoint = ApiReply.of(confirm(UUID.fromString(hold.id()), "idem-d", key));

		assertThat(otherSeats.status()).isEqualTo(422);
		assertThat(otherSeats.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
		assertThat(otherEndpoint.status()).isEqualTo(422);
		assertThat(otherEndpoint.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
		assertThat(seatStatus(eventId, "R0-5")).isEqualTo("AVAILABLE");
		assertThat(payments.chargesFor(UUID.fromString(hold.id()))).isZero();
	}

	@Test
	void keysAreScopedPerUser() {
		String sharedKey = "order-1";

		ApiReply erin = ApiReply.of(postHold("idem-erin-" + eventId, sharedKey, seats("R0-6")));
		ApiReply fred = ApiReply.of(postHold("idem-fred-" + eventId, sharedKey, seats("R0-7")));

		assertThat(erin.status()).isEqualTo(201);
		assertThat(fred.status()).isEqualTo(201);
		assertThat(fred.replayed()).isFalse();
		assertThat(fred.id()).isNotEqualTo(erin.id());
	}

	@Test
	void anErrorAnswerIsStoredTooSoANewAttemptNeedsANewKey() {
		UUID gregsHold = holdSeats(eventId, "idem-greg", "R0-8");
		String key = newKey();
		ApiReply conflict = ApiReply.of(postHold("idem-hana", key, seats("R0-8")));
		client.delete().uri("/api/v1/holds/{id}", gregsHold).header("X-User-Id", "idem-greg")
				.exchange().expectStatus().isNoContent();

		ApiReply retry = ApiReply.of(postHold("idem-hana", key, seats("R0-8")));
		ApiReply newAttempt = ApiReply.of(postHold("idem-hana", newKey(), seats("R0-8")));

		assertThat(conflict.status()).isEqualTo(409);
		assertThat(conflict.code()).isEqualTo("SEAT_UNAVAILABLE");
		assertThat(retry.replayed()).isTrue();
		assertThat(retry.sameAs(conflict)).isTrue();
		assertThat(retry.contentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
		assertThat(newAttempt.status()).isEqualTo(201);
	}

	@Test
	void retriedConfirmReturnsTheSameBookingAndChargesOnce() {
		UUID holdId = holdSeats(eventId, "idem-ivan", "R1-1");
		String key = newKey();

		ApiReply first = ApiReply.of(confirm(holdId, "idem-ivan", key));
		ApiReply retry = ApiReply.of(confirm(holdId, "idem-ivan", key));

		assertThat(first.status()).isEqualTo(201);
		assertThat(retry.replayed()).isTrue();
		assertThat(retry.sameAs(first)).isTrue();
		assertThat(payments.chargesFor(holdId)).isEqualTo(1);
		assertThat(bookingCount(holdId)).isEqualTo(1);
	}

	@Test
	void declinedPaymentIsReplayedForTheSameKeyAndANewKeyPaysAgain() {
		UUID holdId = holdSeats(eventId, "idem-jo", "R1-2");
		payments.declineFor("idem-jo");
		String key = newKey();
		ApiReply declined = ApiReply.of(confirm(holdId, "idem-jo", key));
		payments.approveFor("idem-jo");

		ApiReply retry = ApiReply.of(confirm(holdId, "idem-jo", key));
		ApiReply newAttempt = ApiReply.of(confirm(holdId, "idem-jo", newKey()));

		assertThat(declined.status()).isEqualTo(402);
		assertThat(retry.replayed()).isTrue();
		assertThat(retry.code()).isEqualTo("PAYMENT_FAILED");
		assertThat(newAttempt.status()).isEqualTo(201);
		assertThat(payments.chargesFor(holdId)).isEqualTo(1);
	}

	@Test
	void serverErrorIsNotStoredSoTheSameKeyCanRunAgain() {
		UUID holdId = holdSeats(eventId, "idem-kim", "R1-3");
		payments.crashFor("idem-kim");
		String key = newKey();
		ApiReply crashed = ApiReply.of(confirm(holdId, "idem-kim", key));
		payments.approveFor("idem-kim");

		ApiReply retry = ApiReply.of(confirm(holdId, "idem-kim", key));

		assertThat(crashed.status()).isEqualTo(500);
		assertThat(retry.status()).isEqualTo(201);
		assertThat(retry.replayed()).isFalse();
		assertThat(seatStatus(eventId, "R1-3")).isEqualTo("BOOKED");
	}

	@Test
	void duplicateWaitsForTheFirstRequestThen409IfItTakesTooLong() throws Exception {
		UUID holdId = holdSeats(eventId, "idem-lee", "R1-4");
		String key = newKey();
		ScriptedPaymentGateway.Pause pause = payments.pauseFor("idem-lee", 1);
		Future<ApiReply> first = background.submit(() -> ApiReply.of(confirm(holdId, "idem-lee", key)));
		pause.awaitChargesInFlight();

		// The first confirm is stuck in the payment gateway, longer than the 3s wait timeout.
		ApiReply duplicate = ApiReply.of(confirm(holdId, "idem-lee", key));
		pause.release();
		ApiReply original = first.get(30, TimeUnit.SECONDS);
		ApiReply later = ApiReply.of(confirm(holdId, "idem-lee", key));

		assertThat(duplicate.status()).isEqualTo(409);
		assertThat(duplicate.code()).isEqualTo("IDEMPOTENCY_KEY_IN_PROGRESS");
		assertThat(duplicate.retryAfter()).isEqualTo("1");
		assertThat(original.status()).isEqualTo(201);
		assertThat(later.replayed()).isTrue();
		assertThat(later.sameAs(original)).isTrue();
		assertThat(payments.chargesFor(holdId)).isEqualTo(1);
	}

	@Test
	void aClaimAbandonedByACrashedRequestIsTakenOver() {
		String user = "idem-max";
		String key = newKey();
		String body = seats("R1-5");
		// As if an instance had claimed the key two minutes ago and died before answering.
		jdbc.update("""
				INSERT INTO idempotency_key (key, user_id, request_hash, created_at, expires_at)
				VALUES (?, ?, ?, now() - interval '2 minutes', now() + interval '1 day')
				""", key, user, holdHash(body));

		ApiReply reply = ApiReply.of(postHold(user, key, body));

		assertThat(reply.status()).isEqualTo(201);
		assertThat(reply.replayed()).isFalse();
		assertThat(storedStatus(user, key)).isEqualTo(201);
	}

	@Test
	void anExpiredKeyStartsAFreshRequest() {
		String user = "idem-ned";
		String key = newKey();
		String body = seats("R1-6");
		jdbc.update("""
				INSERT INTO idempotency_key (key, user_id, request_hash, response_status, response_body, expires_at)
				VALUES (?, ?, ?, 201, '{"stale": true}', now() - interval '1 second')
				""", key, user, holdHash(body));

		ApiReply reply = ApiReply.of(postHold(user, key, body));

		assertThat(reply.replayed()).isFalse();
		assertThat(reply.body()).doesNotContainKey("stale");
		assertThat(seatStatus(eventId, "R1-6")).isEqualTo("HELD");
	}

	@Test
	void purgeDeletesExpiredKeysOnly() {
		String user = "idem-purge-" + eventId;
		jdbc.update("INSERT INTO idempotency_key (key, user_id, request_hash, expires_at) VALUES ('old', ?, 'h', now() - interval '1 second')", user);
		jdbc.update("INSERT INTO idempotency_key (key, user_id, request_hash, expires_at) VALUES ('new', ?, 'h', now() + interval '1 day')", user);

		assertThat(idempotency.purgeExpired()).isGreaterThanOrEqualTo(1);

		assertThat(jdbc.queryForList("SELECT key FROM idempotency_key WHERE user_id = ?", String.class, user))
				.containsExactly("new");
	}

	private RestTestClient.ResponseSpec postHold(String userId, String key, String jsonBody) {
		return client.post().uri("/api/v1/events/{id}/holds", eventId)
				.header("X-User-Id", userId)
				.header("Idempotency-Key", key)
				.contentType(MediaType.APPLICATION_JSON)
				.body(jsonBody)
				.exchange();
	}

	/** The body is sent as this exact string, so a test can compute its fingerprint. */
	private static String seats(String seatId) {
		return "{\"seatIds\":[\"" + seatId + "\"]}";
	}

	private String holdHash(String body) {
		return RequestFingerprint.of("POST", "/api/v1/events/" + eventId + "/holds", body.getBytes(StandardCharsets.UTF_8));
	}

	private int holdCount(String userId) {
		return jdbc.queryForObject("SELECT count(*) FROM hold WHERE event_id = ? AND user_id = ?", Integer.class,
				eventId, userId);
	}

	private Integer storedStatus(String userId, String key) {
		return jdbc.queryForObject("SELECT response_status FROM idempotency_key WHERE user_id = ? AND key = ?",
				Integer.class, userId, key);
	}
}
