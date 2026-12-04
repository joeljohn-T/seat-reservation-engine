package io.seatengine.config;

import io.seatengine.infra.FakePaymentGateway;
import io.seatengine.infra.PaymentGateway;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Wires the mock payment gateway from {@code reservation.payment.*}. */
@Configuration(proxyBeanMethods = false)
public class PaymentConfig {

	@Bean
	PaymentGateway paymentGateway(ReservationProperties properties) {
		return new FakePaymentGateway(properties.payment().latency(), properties.payment().failureRate());
	}
}
