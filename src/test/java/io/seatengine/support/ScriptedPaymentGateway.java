package io.seatengine.support;

import io.seatengine.infra.PaymentGateway;
import io.seatengine.infra.PaymentResult;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Payment gateway for tests. It approves instantly by default; a test can make it decline, throw
 * (a crashed gateway), or pause inside {@code charge} until the test says go, for a given user id. Pausing is how the
 * tests put a confirm "in the middle of paying" and then change the hold under its feet.
 *
 * <p>Behaviour is keyed by user id so tests that use different user ids can't affect each other.
 * Tests that script it call {@link #reset()} first.
 */
public class ScriptedPaymentGateway implements PaymentGateway {

	private final Set<String> decliningUsers = ConcurrentHashMap.newKeySet();
	private final Set<String> crashingUsers = ConcurrentHashMap.newKeySet();
	private final Map<String, Pause> pauses = new ConcurrentHashMap<>();
	private final Map<String, UUID> holdByPaymentRef = new ConcurrentHashMap<>();
	private final List<String> refundedRefs = new CopyOnWriteArrayList<>();

	/** Lets a test wait until N charges have reached the gateway, then let them all continue. */
	public static final class Pause {
		private final CountDownLatch arrived;
		private final CountDownLatch released = new CountDownLatch(1);

		Pause(int expectedCharges) {
			this.arrived = new CountDownLatch(expectedCharges);
		}

		/** Blocks until the expected number of charges are waiting inside the gateway. */
		public void awaitChargesInFlight() throws InterruptedException {
			if (!arrived.await(30, TimeUnit.SECONDS)) {
				throw new IllegalStateException("charges never reached the payment gateway");
			}
		}

		public void release() {
			released.countDown();
		}
	}

	public void reset() {
		decliningUsers.clear();
		crashingUsers.clear();
		pauses.values().forEach(Pause::release);
		pauses.clear();
	}

	public void declineFor(String userId) {
		decliningUsers.add(userId);
	}

	public void approveFor(String userId) {
		decliningUsers.remove(userId);
		crashingUsers.remove(userId);
	}

	/** Makes this user's charges throw, as if the gateway had crashed. Undo with {@link #approveFor}. */
	public void crashFor(String userId) {
		crashingUsers.add(userId);
	}

	/** Makes the next {@code expectedCharges} charges of this user wait until {@link Pause#release()}. */
	public Pause pauseFor(String userId, int expectedCharges) {
		Pause pause = new Pause(expectedCharges);
		pauses.put(userId, pause);
		return pause;
	}

	/** Approved charges for this hold. */
	public long chargesFor(UUID holdId) {
		return holdByPaymentRef.values().stream().filter(holdId::equals).count();
	}

	/** Refunds of approved charges for this hold. */
	public long refundsFor(UUID holdId) {
		return refundedRefs.stream().filter(ref -> holdId.equals(holdByPaymentRef.get(ref))).count();
	}

	@Override
	public PaymentResult charge(UUID holdId, String userId, long amountCents) {
		Pause pause = pauses.get(userId);
		if (pause != null) {
			pause.arrived.countDown();
			try {
				if (!pause.released.await(30, TimeUnit.SECONDS)) {
					throw new IllegalStateException("test never released the paused payment");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		}
		if (crashingUsers.contains(userId)) {
			throw new IllegalStateException("payment gateway crashed (scripted by test)");
		}
		if (decliningUsers.contains(userId)) {
			return new PaymentResult.Declined("declined by test");
		}
		String ref = "test-pay-" + UUID.randomUUID();
		holdByPaymentRef.put(ref, holdId);
		return new PaymentResult.Approved(ref);
	}

	@Override
	public void refund(String paymentRef) {
		refundedRefs.add(paymentRef);
	}
}
