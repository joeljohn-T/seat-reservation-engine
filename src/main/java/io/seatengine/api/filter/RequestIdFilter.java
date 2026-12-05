package io.seatengine.api.filter;

import io.seatengine.infra.LogContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Gives every request an id, puts it in the logging MDC (so every log line of the request
 * carries it) and returns it in the {@code X-Request-Id} response header, so a client can quote
 * it when reporting a problem.
 *
 * <p>If the caller (or a proxy in front of us) already sent an {@code X-Request-Id}, it is kept,
 * so one id follows the request across services. It is only accepted if it is short and made of
 * safe characters; anything else is replaced, so a client can't inject fake log content.
 *
 * <p>Runs first, before {@link RateLimitFilter} and {@link IdempotencyFilter}, so their log lines
 * and error responses are covered too.
 */
@Component
@Order(RequestIdFilter.ORDER)
public class RequestIdFilter extends OncePerRequestFilter {

	/** Before {@link RateLimitFilter#ORDER}. */
	public static final int ORDER = -10;
	public static final String HEADER = "X-Request-Id";

	private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");

	@Override
	protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
			throws ServletException, IOException {
		String requestId = requestIdFrom(request.getHeader(HEADER));
		response.setHeader(HEADER, requestId);
		MDC.put(LogContext.REQUEST_ID, requestId);
		try {
			chain.doFilter(request, response);
		} finally {
			MDC.remove(LogContext.REQUEST_ID);
		}
	}

	/** The caller's id if it is safe to log, otherwise a new random one. */
	static String requestIdFrom(String header) {
		if (header != null && SAFE_ID.matcher(header).matches()) {
			return header;
		}
		return UUID.randomUUID().toString();
	}
}
