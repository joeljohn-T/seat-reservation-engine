package io.seatengine.api;

import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.ReservationException;
import io.seatengine.service.DemoService;
import io.seatengine.service.DemoService.ResetResult;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Resets the demo event. Protected by a shared secret, {@code ADMIN_TOKEN}, sent in the
 * {@code X-Admin-Token} header. Without a configured token the endpoint is turned off.
 *
 * <p>The token is compared with {@link MessageDigest#isEqual}, whose running time doesn't depend
 * on where the first difference is, so response times don't reveal how much of a guess was right.
 */
@RestController
public class AdminDemoController {

	static final String TOKEN_HEADER = "X-Admin-Token";

	private final DemoService demo;
	private final String adminToken;

	public AdminDemoController(DemoService demo, ReservationProperties properties) {
		this.demo = demo;
		this.adminToken = properties.demo().adminToken();
	}

	/** 404 ADMIN_DISABLED without a configured token; 401 ADMIN_TOKEN_INVALID for a missing or wrong one. */
	@PostMapping("/api/v1/admin/demo/reset")
	public ResetResult reset(@RequestHeader(name = TOKEN_HEADER, required = false) String token) {
		if (adminToken == null || adminToken.isBlank()) {
			throw new ReservationException(ErrorCode.ADMIN_DISABLED, "the admin endpoint is turned off (no ADMIN_TOKEN set)");
		}
		if (token == null || !MessageDigest.isEqual(
				token.getBytes(StandardCharsets.UTF_8), adminToken.getBytes(StandardCharsets.UTF_8))) {
			throw new ReservationException(ErrorCode.ADMIN_TOKEN_INVALID, "missing or wrong " + TOKEN_HEADER);
		}
		return demo.reset();
	}
}
