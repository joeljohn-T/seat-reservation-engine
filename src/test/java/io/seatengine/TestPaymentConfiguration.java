package io.seatengine;

import io.seatengine.support.ScriptedPaymentGateway;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Replaces the fake payment gateway with one tests can script. Registered for every
 * integration test (not per class), so all tests still share one application context.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestPaymentConfiguration {

	@Bean
	@Primary
	ScriptedPaymentGateway scriptedPaymentGateway() {
		return new ScriptedPaymentGateway();
	}
}
