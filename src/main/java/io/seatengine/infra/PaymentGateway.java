package io.seatengine.infra;

import java.util.UUID;

/**
 * Takes money for a hold. The only implementation is a fake ({@link FakePaymentGateway});
 * the interface marks where a real provider would plug in.
 *
 * <p>The confirm flow calls {@link #charge} <b>outside</b> any database transaction, because a
 * payment call is slow and its latency isn't under our control. If the hold turns out to be
 * unusable after the charge (it expired or was released meanwhile), the flow calls
 * {@link #refund}.
 */
public interface PaymentGateway {

	/**
	 * Charges the user for a hold.
	 *
	 * @param holdId identifies what is being paid for. A real provider would receive it as the
	 *               idempotency key of the charge, so a retried call can't take the money twice.
	 * @return {@link PaymentResult.Approved} with a payment reference, or {@link PaymentResult.Declined}
	 */
	PaymentResult charge(UUID holdId, String userId, long amountCents);

	/** Gives back the money of an approved charge. */
	void refund(String paymentRef);
}
