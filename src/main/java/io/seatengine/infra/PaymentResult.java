package io.seatengine.infra;

/** Outcome of {@link PaymentGateway#charge}. */
public sealed interface PaymentResult {

	/** The money was taken; {@code paymentRef} is needed to refund it. */
	record Approved(String paymentRef) implements PaymentResult {
	}

	/** The charge was refused and no money was taken. */
	record Declined(String reason) implements PaymentResult {
	}
}
