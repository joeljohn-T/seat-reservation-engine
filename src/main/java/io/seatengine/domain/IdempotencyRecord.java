package io.seatengine.domain;

/**
 * One row of {@code idempotency_key} as the duplicate request sees it. The two flags are worked
 * out with the database clock, like every other time comparison in this service.
 *
 * @param requestHash the {@link RequestFingerprint} of the request that claimed the key
 * @param response    the stored response, or null while the first request is still running
 * @param expired     the key is older than its time to live and may be claimed afresh
 * @param abandoned   the key has had no response for so long that the request that claimed it
 *                    must have died (for example the instance crashed), so it may be taken over
 */
public record IdempotencyRecord(String requestHash, StoredResponse response, boolean expired, boolean abandoned) {

	public boolean completed() {
		return response != null;
	}
}
