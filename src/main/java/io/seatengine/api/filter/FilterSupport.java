package io.seatengine.api.filter;

import io.seatengine.domain.ReservationException;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerExceptionResolver;

import java.util.regex.Pattern;

/** Path matching and error responses shared by the filters. */
final class FilterSupport {

	/** {@code POST /api/v1/events/{eventId}/holds}. */
	static final Pattern CREATE_HOLD = Pattern.compile("/api/v1/events/[^/]+/holds");
	/** {@code POST /api/v1/holds/{holdId}/confirm}. */
	static final Pattern CONFIRM_HOLD = Pattern.compile("/api/v1/holds/[^/]+/confirm");
	/** {@code POST /api/v1/demo/race}. */
	static final Pattern DEMO_RACE = Pattern.compile("/api/v1/demo/race");

	private FilterSupport() {
	}

	/** The request path without the context path, e.g. {@code /api/v1/holds/123/confirm}. */
	static String path(HttpServletRequest request) {
		return request.getRequestURI().substring(request.getContextPath().length());
	}

	static boolean isPost(HttpServletRequest request, Pattern path) {
		return "POST".equals(request.getMethod()) && path.matcher(path(request)).matches();
	}

	/**
	 * Answers the request with the Problem Details response for {@code error}. Filters run
	 * before Spring MVC, so an exception thrown here would skip the {@code @RestControllerAdvice};
	 * handing it to Spring's exception resolver instead runs the same handler that controllers
	 * use, so errors from filters look exactly like every other error. That includes errors that
	 * are not a {@link ReservationException}: for example, no free database connection becomes
	 * 503 CONTENTION, exactly as it does in a controller.
	 */
	static void reject(HandlerExceptionResolver resolver, HttpServletRequest request, HttpServletResponse response,
			Exception error) throws ServletException {
		if (resolver.resolveException(request, response, null, error) == null) {
			throw new ServletException(error);
		}
	}
}
