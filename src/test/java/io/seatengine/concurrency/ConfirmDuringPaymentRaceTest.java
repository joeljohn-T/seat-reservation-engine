package io.seatengine.concurrency;

import io.seatengine.AbstractIntegrationTest;
import io.seatengine.service.HoldExpiryService;
import io.seatengine.support.InvariantChecker;
import io.seatengine.support.ScriptedPaymentGateway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.client.EntityExchangeResult;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What happens when the hold changes while its confirm is in the middle of paying. The payment
 * gateway is paused inside {@code charge}, the test changes the hold, then lets the payment
 * finish. Chosen behaviour: <b>expiry wins, the payment is refunded</b> (see BookingService).
 */
class ConfirmDuringPaymentRaceTest extends AbstractIntegrationTest {

	@Autowired
	private ScriptedPaymentGateway payments;

	@Autowired
	private HoldExpiryService expiry;

	private final ExecutorService background = Executors.newCachedThreadPool();
	private UUID eventId;

	/** HTTP status and body of a confirm call that ran in the background. */
	private record Outcome(int status, String body) {
		boolean hasCode(String code) {
			return body != null && body.contains("\"code\":\"" + code + "\"");
		}
	}

	@BeforeEach
	void setUp() {
		payments.reset();
		eventId = createEvent(createVenue(1, 5).id()).id();
	}

	@AfterEach
	void tearDown() {
		payments.reset();
		background.shutdownNow();
	}

	@Test
	void sweeperExpiresTheHoldDuringPayment_seatGoesToSomeoneElse_paymentRefunded() throws Exception {
		UUID holdId = holdSeats(eventId, "race-alice-1", "R0-1");
		ScriptedPaymentGateway.Pause pause = payments.pauseFor("race-alice-1", 1);
		Future<Outcome> confirming = confirmInBackground(holdId, "race-alice-1");
		pause.awaitChargesInFlight();

		expireNow(holdId);
		expiry.sweep();
		UUID bobsHold = holdSeats(eventId, "race-bob-1", "R0-1");  // the freed seat is taken at once
		pause.release();

		Outcome outcome = confirming.get(30, TimeUnit.SECONDS);
		assertThat(outcome.status()).isEqualTo(410);
		assertThat(outcome.hasCode("HOLD_EXPIRED")).isTrue();
		assertThat(payments.chargesFor(holdId)).isEqualTo(1);
		assertThat(payments.refundsFor(holdId)).isEqualTo(1);
		assertThat(bookingCount(holdId)).isZero();
		assertThat(jdbc.queryForObject("SELECT hold_id FROM event_seat WHERE event_id = ? AND seat_id = 'R0-1'",
				UUID.class, eventId)).isEqualTo(bobsHold);
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	@Test
	void holdTimeRunsOutDuringPaymentBeforeAnySweep_confirmExpiresItItself() throws Exception {
		UUID holdId = holdSeats(eventId, "race-alice-2", "R0-2", "R0-3");
		ScriptedPaymentGateway.Pause pause = payments.pauseFor("race-alice-2", 1);
		Future<Outcome> confirming = confirmInBackground(holdId, "race-alice-2");
		pause.awaitChargesInFlight();

		expireNow(holdId);  // time is up, but no sweeper runs
		pause.release();

		Outcome outcome = confirming.get(30, TimeUnit.SECONDS);
		assertThat(outcome.status()).isEqualTo(410);
		assertThat(outcome.hasCode("HOLD_EXPIRED")).isTrue();
		assertThat(payments.refundsFor(holdId)).isEqualTo(1);
		assertThat(holdStatus(holdId)).isEqualTo("EXPIRED");
		assertThat(seatStatus(eventId, "R0-2")).isEqualTo("AVAILABLE");
		assertThat(seatStatus(eventId, "R0-3")).isEqualTo("AVAILABLE");
		assertThat(bookingCount(holdId)).isZero();
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	@Test
	void userReleasesTheHoldDuringPayment_paymentRefunded() throws Exception {
		UUID holdId = holdSeats(eventId, "race-alice-3", "R0-4");
		ScriptedPaymentGateway.Pause pause = payments.pauseFor("race-alice-3", 1);
		Future<Outcome> confirming = confirmInBackground(holdId, "race-alice-3");
		pause.awaitChargesInFlight();

		client.delete().uri("/api/v1/holds/{id}", holdId).header("X-User-Id", "race-alice-3")
				.exchange().expectStatus().isNoContent();
		pause.release();

		Outcome outcome = confirming.get(30, TimeUnit.SECONDS);
		assertThat(outcome.status()).isEqualTo(409);
		assertThat(outcome.hasCode("HOLD_RELEASED")).isTrue();
		assertThat(payments.refundsFor(holdId)).isEqualTo(1);
		assertThat(seatStatus(eventId, "R0-4")).isEqualTo("AVAILABLE");
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	@Test
	void twoConfirmsOfOneHoldAtOnce_oneBooksTheOtherIsRefunded() throws Exception {
		UUID holdId = holdSeats(eventId, "race-alice-4", "R0-5");
		ScriptedPaymentGateway.Pause pause = payments.pauseFor("race-alice-4", 2);
		Future<Outcome> first = confirmInBackground(holdId, "race-alice-4");
		Future<Outcome> second = confirmInBackground(holdId, "race-alice-4");
		pause.awaitChargesInFlight();  // both passed step 1 and are paying
		pause.release();

		List<Outcome> outcomes = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
		assertThat(outcomes).extracting(Outcome::status).containsExactlyInAnyOrder(201, 409);
		assertThat(outcomes).filteredOn(o -> o.status() == 409).allMatch(o -> o.hasCode("HOLD_ALREADY_CONFIRMED"));
		assertThat(payments.chargesFor(holdId)).isEqualTo(2);
		assertThat(payments.refundsFor(holdId)).isEqualTo(1);
		assertThat(bookingCount(holdId)).isEqualTo(1);
		assertThat(seatStatus(eventId, "R0-5")).isEqualTo("BOOKED");
		assertThat(InvariantChecker.violations(jdbc, eventId)).isEmpty();
	}

	private Future<Outcome> confirmInBackground(UUID holdId, String userId) {
		return background.submit(() -> {
			EntityExchangeResult<String> result = confirm(holdId, userId).expectBody(String.class).returnResult();
			return new Outcome(result.getStatus().value(), result.getResponseBody());
		});
	}
}
