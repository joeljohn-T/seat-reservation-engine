package io.seatengine.api.filter;

import io.seatengine.api.HoldController;
import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.ReservationException;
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
import java.util.Map;

/**
 * Limits how fast one user can create holds ({@code POST /api/v1/events/{id}/holds}): a token
 * bucket per {@code X-User-Id}, {@code reservation.rate-limit.*}. Over the limit, the answer is
 * 429 RATE_LIMITED with a {@code Retry-After} header (seconds).
 *
 * <p>It runs <b>before</b> the idempotency filter: it is the cheapest check (one Redis call),
 * so it should protect everything behind it, including the idempotency table. A 429 therefore
 * never claims the Idempotency-Key, and a retry with the same key after waiting runs normally.
 *
 * <p>Requests without a user id pass through untouched; the controller rejects them.
 */
@Component
@Order(RateLimitFilter.ORDER)
public class RateLimitFilter extends OncePerRequestFilter {

	/** Before {@link IdempotencyFilter#ORDER}. */
	public static final int ORDER = 0;

	private final TokenBucketRateLimiter limiter;
	private final ReservationProperties.RateLimit settings;
	private final HandlerExceptionResolver exceptionResolver;

	public RateLimitFilter(TokenBucketRateLimiter limiter, ReservationProperties properties,
			@Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
		this.limiter = limiter;
		this.settings = properties.rateLimit();
		this.exceptionResolver = exceptionResolver;
	}

	@Override
	protected boolean shouldNotFilter(HttpServletRequest request) {
		return !FilterSupport.isPost(request, FilterSupport.CREATE_HOLD);
	}

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String userId = request.getHeader(HoldController.USER_HEADER);
		if (userId == null || userId.isBlank()) {
			chain.doFilter(request, response);
			return;
		}
		TokenBucketRateLimiter.Decision decision = limiter.tryAcquire(
				"ratelimit:hold:" + userId, settings.holdsPerSecond(), settings.holdBurst());
		if (decision.allowed()) {
			chain.doFilter(request, response);
			return;
		}
		FilterSupport.reject(exceptionResolver, request, response, new ReservationException(ErrorCode.RATE_LIMITED,
				"too many hold requests; slow down and retry after the Retry-After delay", Map.of(),
				decision.retryAfter()));
	}
}
