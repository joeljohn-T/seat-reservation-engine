package io.seatengine.api.filter;

import io.seatengine.api.HoldController;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.RequestFingerprint;
import io.seatengine.domain.ReservationException;
import io.seatengine.domain.StoredResponse;
import io.seatengine.service.IdempotencyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Requires an {@code Idempotency-Key} header on {@code POST /api/v1/events/{id}/holds} and
 * {@code POST /api/v1/holds/{id}/confirm}, and makes retries with the same key safe: the
 * request runs once and every retry gets the same response (see {@link IdempotencyService}).
 *
 * <p>Keys are scoped per {@code X-User-Id}. A request without a user id passes through
 * untouched; the controller rejects it with MISSING_HEADER before anything happens.
 *
 * <p>A replayed response has the same status, Content-Type, Location and JSON body as the
 * original, plus the header {@code Idempotent-Replayed: true}. The body is stored as jsonb, so
 * a replay has the same JSON content but its key order and spacing may differ from the
 * original bytes.
 *
 * <p>Errors from the filter itself: missing key, 400 MISSING_HEADER; key longer than 255
 * characters, 400 INVALID_IDEMPOTENCY_KEY; key reused for a different request, 422
 * IDEMPOTENCY_KEY_REUSED; first request still running after the wait timeout, 409
 * IDEMPOTENCY_KEY_IN_PROGRESS.
 */
@Component
@Order(IdempotencyFilter.ORDER)
public class IdempotencyFilter extends OncePerRequestFilter {

	public static final String HEADER = "Idempotency-Key";
	public static final String REPLAYED_HEADER = "Idempotent-Replayed";
	/** After {@link RateLimitFilter#ORDER}. */
	public static final int ORDER = 1;
	static final int MAX_KEY_LENGTH = 255;

	private final IdempotencyService idempotency;
	private final HandlerExceptionResolver exceptionResolver;

	public IdempotencyFilter(IdempotencyService idempotency,
			@Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
		this.idempotency = idempotency;
		this.exceptionResolver = exceptionResolver;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !FilterSupport.isPost(request, FilterSupport.CREATE_HOLD)
				&& !FilterSupport.isPost(request, FilterSupport.CONFIRM_HOLD);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String userId = request.getHeader(HoldController.USER_HEADER);
		if (userId == null || userId.isBlank()) {
			chain.doFilter(request, response);
			return;
		}
		String key = request.getHeader(HEADER);
		CachedBodyRequest cachedRequest = new CachedBodyRequest(request);
		IdempotencyService.Claim claim;
		try {
			validate(key);
			String hash = RequestFingerprint.of(request.getMethod(), FilterSupport.path(request), cachedRequest.body());
			claim = idempotency.claim(userId, key, hash);
		} catch (RuntimeException e) {
			// Our own rejections (400/409/422), but also infrastructure failures: when the
			// connection pool is exhausted, the claim's INSERT throws CannotGetJdbcConnectionException.
			// Letting that escape the filter gave a bare servlet 500; the shared handler answers
			// 503 CONTENTION with Retry-After, like the same failure anywhere else. Nothing ran, so
			// a retry with the same key is safe.
			FilterSupport.reject(exceptionResolver, request, response, e);
			return;
		}
		switch (claim) {
			case IdempotencyService.Claim.Replay replay -> writeReplay(response, replay.response());
			case IdempotencyService.Claim.Owned owned -> runAndStore(cachedRequest, response, chain, userId, key);
		}
	}

	private static void validate(String key) {
		if (key == null || key.isBlank()) {
			throw new ReservationException(ErrorCode.MISSING_HEADER, "Required header '" + HEADER + "' is not present.",
					Map.of("header", HEADER));
		}
		if (key.length() > MAX_KEY_LENGTH) {
			throw new ReservationException(ErrorCode.INVALID_IDEMPOTENCY_KEY,
					HEADER + " must be at most " + MAX_KEY_LENGTH + " characters; a UUID is a good choice");
		}
	}

	/**
	 * Runs the request with its response buffered, stores the response under the key, then sends
	 * it. If the request throws instead of answering, the claim is given up so a retry can run.
	 */
	private void runAndStore(CachedBodyRequest request, HttpServletResponse response, FilterChain chain,
			String userId, String key) throws ServletException, IOException {
		ContentCachingResponseWrapper buffered = new ContentCachingResponseWrapper(response);
		boolean stored = false;
		try {
			chain.doFilter(request, buffered);
			StoredResponse result = toStoredResponse(buffered);
			if (result != null) {
				idempotency.complete(userId, key, result);
				stored = true;
			}
		} finally {
			if (!stored) {
				idempotency.release(userId, key);
			}
			buffered.copyBodyToResponse();
		}
	}

	/** The response to store, or null if its body isn't JSON (then it can't go in the jsonb column). */
	private static StoredResponse toStoredResponse(ContentCachingResponseWrapper response) {
		byte[] body = response.getContentAsByteArray();
		String contentType = response.getContentType();
		if (body.length > 0 && !isJson(contentType)) {
			return null;
		}
		return new StoredResponse(response.getStatus(), contentType, response.getHeader(HttpHeaders.LOCATION),
				body.length > 0 ? new String(body, StandardCharsets.UTF_8) : null);
	}

	/** application/json, or any {@code +json} type such as application/problem+json. */
	private static boolean isJson(String contentType) {
		if (contentType == null) {
			return false;
		}
		MediaType type = MediaType.parseMediaType(contentType);
		return "json".equals(type.getSubtype()) || "json".equals(type.getSubtypeSuffix());
	}

	private static void writeReplay(HttpServletResponse response, StoredResponse stored) throws IOException {
		response.setStatus(stored.status());
		response.setHeader(REPLAYED_HEADER, "true");
		if (stored.location() != null) {
			response.setHeader(HttpHeaders.LOCATION, stored.location());
		}
		if (stored.contentType() != null) {
			response.setContentType(stored.contentType());
		}
		if (stored.body() != null) {
			byte[] body = stored.body().getBytes(StandardCharsets.UTF_8);
			response.setContentLength(body.length);
			response.getOutputStream().write(body);
		}
	}
}
