package io.seatengine.concurrency;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.support.ApiReply;
import io.seatengine.support.ConcurrentRunner.Outcome;
import io.seatengine.support.InvariantChecker;
import io.seatengine.support.ScriptedPaymentGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.seatengine.support.ConcurrentRunner.runConcurrently;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 100 identical requests with the same Idempotency-Key, all released at once, through the real
 * HTTP stack. Exactly one may run; all must get the same answer.
 *
 * <p>Runs once, with the configured strategy, rather than once per strategy: the idempotency
 * filter decides before any strategy is called, so the strategy can't change the outcome.
 */
class IdempotencyConcurrencyTest extends AbstractIntegrationTest {

	private static final int REQUESTS = 100;

	@Autowired
	private ScriptedPaymentGateway payments;

	private UUID eventId;

	@BeforeEach
	void setUp() {
		payments.reset();
		eventId = createEvent(createVenue(1, 10).id()).id();
	}

	@Test
	void hundredHoldsWithOneKey_oneHoldCreatedAndEveryResponseIdentical() {
		String key = newKey();

		List<Outcome<ApiReply>> outcomes = runConcurrently(REQUESTS, i -> ApiReply.of(
				client.post().uri("/api/v1/events/{id}/holds", eventId)
						.header("X-User-Id", "storm-holder")
						.header("Idempotency-Key", key)
						.contentType(MediaType.APPLICATION_JSON)
						.body(Map.of("seatIds", List.of("R0-1", "R0-2")))
						.exchange()));

		List<ApiReply> replies = repliesOf(outcomes);
		assertEveryReplyIsTheOriginal(replies, 201);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM hold WHERE event_id = ? AND user_id = 'storm-holder'",
				Integer.class, eventId)).isEqualTo(1);
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	@Test
	void hundredConfirmsWithOneKey_chargedOnceBookedOnceEveryResponseIdentical() {
		UUID holdId = holdSeats(eventId, "storm-buyer", "R0-5");
		String key = newKey();

		List<Outcome<ApiReply>> outcomes = runConcurrently(REQUESTS,
				i -> ApiReply.of(confirm(holdId, "storm-buyer", key)));

		List<ApiReply> replies = repliesOf(outcomes);
		assertEveryReplyIsTheOriginal(replies, 201);
		assertThat(payments.chargesFor(holdId)).isEqualTo(1);
		assertThat(payments.refundsFor(holdId)).isZero();
		assertThat(bookingCount(holdId)).isEqualTo(1);
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	private static List<ApiReply> repliesOf(List<Outcome<ApiReply>> outcomes) {
		assertThat(outcomes).allSatisfy(o -> assertThat(o.error()).isNull());
		return outcomes.stream().map(Outcome::value).toList();
	}

	/** One reply ran the request; the other 99 are replays equal to it. */
	private static void assertEveryReplyIsTheOriginal(List<ApiReply> replies, int status) {
		List<ApiReply> originals = replies.stream().filter(r -> !r.replayed()).toList();
		assertThat(originals).hasSize(1);
		ApiReply original = originals.getFirst();
		assertThat(original.status()).isEqualTo(status);
		assertThat(replies).allSatisfy(r -> assertThat(r.sameAs(original)).as("%s equals %s", r, original).isTrue());
	}
}
