package io.seatengine.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The hash stored next to an idempotency key, used to tell "the same request again" (replay
 * the stored response) from "a different request reusing the key" (reject with 422).
 *
 * <p>It is SHA-256 over the HTTP method, the path and the raw body bytes. The path is part of it
 * so that one key can't be used for a hold and then for a confirm. The body is hashed byte for
 * byte, not as parsed JSON: a client retrying a request resends exactly the same bytes, and
 * byte comparison has no edge cases (key order, number formats, duplicate keys). The cost is
 * that the same JSON with different whitespace counts as a different request.
 */
public final class RequestFingerprint {

	private RequestFingerprint() {
	}

	/** Returns the fingerprint as 64 lowercase hex characters. */
	public static String of(String method, String path, byte[] body) {
		MessageDigest sha256 = newSha256();
		sha256.update(method.getBytes(StandardCharsets.UTF_8));
		sha256.update((byte) '\n');
		sha256.update(path.getBytes(StandardCharsets.UTF_8));
		sha256.update((byte) '\n');
		sha256.update(body);
		return HexFormat.of().formatHex(sha256.digest());
	}

	private static MessageDigest newSha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("every JVM must support SHA-256", e);
		}
	}
}
