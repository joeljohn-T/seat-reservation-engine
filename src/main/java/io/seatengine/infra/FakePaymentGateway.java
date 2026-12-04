package io.seatengine.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Simulated payment provider: every charge waits {@code latency} (like a network call) and is
 * then declined with probability {@code failureRate}. Both come from
 * {@code reservation.payment.*}, so load tests can model a slow or flaky provider.
 *
 * <p>Thread-safe: it keeps no state, and {@link ThreadLocalRandom} gives each thread its own generator.
 */
public class FakePaymentGateway implements PaymentGateway {

	private static final Logger log = LoggerFactory.getLogger(FakePaymentGateway.class);

	private final Duration latency;
	private final double failureRate;

	public FakePaymentGateway(Duration latency, double failureRate) {
		this.latency = latency;
		this.failureRate = failureRate;
	}

	@Override
	public PaymentResult charge(UUID holdId, String userId, long amountCents) {
		simulateLatency();
		if (ThreadLocalRandom.current().nextDouble() < failureRate) {
			return new PaymentResult.Declined("card declined (simulated)");
		}
		return new PaymentResult.Approved("pay_" + UUID.randomUUID());
	}

	@Override
	public void refund(String paymentRef) {
		simulateLatency();
		log.info("Refunded payment {}", paymentRef);
	}

	private void simulateLatency() {
		if (latency.isZero()) {
			return;
		}
		try {
			Thread.sleep(latency);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("interrupted while waiting for the payment provider", e);
		}
	}
}
