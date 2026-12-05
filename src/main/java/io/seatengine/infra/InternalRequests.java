package io.seatengine.infra;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Marks the hold requests that the race demo sends to its own API, so the per-IP hold limit
 * doesn't count them: 50 requests from 127.0.0.1 at once would otherwise exceed it. They are
 * still limited per user and still go through idempotency, like any other request.
 *
 * <p>The marker is a random secret made at startup and never sent to a browser, so an outside
 * client can't use the header to skip the limit. It is compared in constant time.
 */
@Component
public class InternalRequests {

	public static final String HEADER = "X-Demo-Race";

	private final String token;

	public InternalRequests() {
		byte[] bytes = new byte[32];
		new SecureRandom().nextBytes(bytes);
		this.token = HexFormat.of().formatHex(bytes);
	}

	/** The header value that marks a request as sent by this application. */
	public String token() {
		return token;
	}

	/** Whether the request carries this application's own marker. */
	public boolean isInternal(HttpServletRequest request) {
		String value = request.getHeader(HEADER);
		return value != null && MessageDigest.isEqual(
				value.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
	}
}
