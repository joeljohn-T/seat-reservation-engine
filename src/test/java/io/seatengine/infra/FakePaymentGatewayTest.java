package io.seatengine.infra;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class FakePaymentGatewayTest {

	@Test
	void failureRateZeroAlwaysApprovesWithDistinctReferences() {
		FakePaymentGateway gateway = new FakePaymentGateway(Duration.ZERO, 0.0);

		PaymentResult first = gateway.charge(UUID.randomUUID(), "u1", 5000);
		PaymentResult second = gateway.charge(UUID.randomUUID(), "u1", 5000);

		assertThat(first).isInstanceOf(PaymentResult.Approved.class);
		assertThat(second).isInstanceOf(PaymentResult.Approved.class);
		assertThat(((PaymentResult.Approved) first).paymentRef()).isNotEqualTo(((PaymentResult.Approved) second).paymentRef());
	}

	@Test
	void failureRateOneAlwaysDeclines() {
		FakePaymentGateway gateway = new FakePaymentGateway(Duration.ZERO, 1.0);

		for (int i = 0; i < 20; i++) {
			assertThat(gateway.charge(UUID.randomUUID(), "u1", 5000)).isInstanceOf(PaymentResult.Declined.class);
		}
	}

	@Test
	void chargeTakesAtLeastTheConfiguredLatency() {
		FakePaymentGateway gateway = new FakePaymentGateway(Duration.ofMillis(100), 0.0);

		long start = System.nanoTime();
		gateway.charge(UUID.randomUUID(), "u1", 5000);

		assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(100));
	}
}
