package io.seatengine.api.filter;

import io.seatengine.api.HoldController;
import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.ReservationException;
import io.seatengine.infra.InternalRequests;
import io.seatengine.infra.TokenBucketRateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

/**
 * Token-bucket rate limits (one Redis bucket per key, see {@link TokenBucketRateLimiter}). Over
 * a limit, the answer is 429 RATE_LIMITED with a {@code Retry-After} header (seconds).
 *
 * <ul>
 *   <li><b>Per user</b> on {@code POST /api/v1/events/{id}/holds}: bucket per {@code X-User-Id}
 *       ({@code reservation.rate-limit.holds-per-second} / {@code hold-burst}).</li>
 *   <li><b>Per client IP</b> on the same endpoint, when {@code ip-holds-enabled} (production).
 *       User ids aren't authenticated, so on a public site anyone can invent new ones; the IP
 *       is what a flood has in common. The race demo's own requests are exempt
 *       ({@link InternalRequests}); they still count per user.</li>
 *   <li><b>Per client IP</b> on {@code POST /api/v1/demo/race}, which sends many holds at once.</li>
 * </ul>
 *
 * <p>It runs <b>before</b> the idempotency filter: it is the cheapest check (one Redis call per
 * bucket), so it should protect everything behind it, including the idempotency table. A 429
 * therefore never claims the Idempotency-Key, and a retry with the same key after waiting runs
 * normally.
 *
 * <p>The client IP is {@link HttpServletRequest#getRemoteAddr()}. Behind a proxy, production sets
 * {@code server.forward-headers-strategy: native}, so Tomcat takes it from
 * {@code X-Forwarded-For}, reading from the right and skipping only trusted (private-network)
 * proxies; a client can't choose its own IP by adding fake entries on the left.
 */
@Component
@Order(RateLimitFilter.ORDER)
public class RateLimitFilter extends OncePerRequestFilter {

	/** Before {@link IdempotencyFilter#ORDER}. */
	public static final int ORDER = 0;

	private final TokenBucketRateLimiter limiter;
	private final ReservationProperties.RateLimit settings;
	private final InternalRequests internal;
	private final HandlerExceptionResolver exceptionResolver;

	public RateLimitFilter(TokenBucketRateLimiter limiter, ReservationProperties properties, InternalRequests internal,
			@Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
		this.limiter = limiter;
		this.settings = properties.rateLimit();
		this.internal = internal;
		this.exceptionResolver = exceptionResolver;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !FilterSupport.isPost(request, FilterSupport.CREATE_HOLD)
				&& !FilterSupport.isPost(request, FilterSupport.DEMO_RACE);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		TokenBucketRateLimiter.Decision decision = FilterSupport.isPost(request, FilterSupport.DEMO_RACE)
				? limiter.tryAcquire("ratelimit:race-ip:" + request.getRemoteAddr(),
						settings.racePerSecond(), settings.raceBurst())
				: checkHold(request);
		if (decision.allowed()) {
			chain.doFilter(request, response);
			return;
		}
		FilterSupport.reject(exceptionResolver, request, response, new ReservationException(ErrorCode.RATE_LIMITED,
				"too many requests; slow down and retry after the Retry-After delay", Map.of(),
				decision.retryAfter()));
	}

	private TokenBucketRateLimiter.Decision checkHold(HttpServletRequest request) {
		if (settings.ipHoldsEnabled() && !internal.isInternal(request)) {
			TokenBucketRateLimiter.Decision byIp = limiter.tryAcquire("ratelimit:hold-ip:" + request.getRemoteAddr(),
					settings.ipHoldsPerSecond(), settings.ipHoldBurst());
			if (!byIp.allowed()) {
				return byIp;
			}
		}
		String userId = request.getHeader(HoldController.USER_HEADER);
		if (userId == null || userId.isBlank()) {
			// No bucket to charge; the controller rejects the request with MISSING_HEADER.
			return new TokenBucketRateLimiter.Decision(true, Duration.ZERO);
		}
		return limiter.tryAcquire("ratelimit:hold:" + userId, settings.holdsPerSecond(), settings.holdBurst());
	}
}
