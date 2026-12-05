package io.seatengine.api.filter;

import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.ReservationException;
import io.seatengine.infra.InternalRequests;
import io.seatengine.infra.TokenBucketRateLimiter;
import io.seatengine.infra.TokenBucketRateLimiter.Decision;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Which buckets each request is charged to. The buckets themselves are tested against real Redis. */
class RateLimitFilterTest {

	private static final Decision ALLOW = new Decision(true, Duration.ZERO);
	private static final Decision DENY = new Decision(false, Duration.ofSeconds(3));

	private final TokenBucketRateLimiter limiter = mock(TokenBucketRateLimiter.class);
	private final HandlerExceptionResolver resolver = mock(HandlerExceptionResolver.class);
	private final InternalRequests internal = new InternalRequests();
	private final FilterChain chain = mock(FilterChain.class);

	@Test
	void perIpHoldLimitRefusesWhenItsBucketIsEmpty() throws Exception {
		when(limiter.tryAcquire(startsWith("ratelimit:hold-ip:"), anyDouble(), anyInt())).thenReturn(DENY);
		when(resolver.resolveException(any(), any(), any(), any())).thenReturn(new ModelAndView());

		filter(true).doFilter(holdRequest(), new MockHttpServletResponse(), chain);

		ArgumentCaptor<Exception> error = ArgumentCaptor.forClass(Exception.class);
		verify(resolver).resolveException(any(), any(), any(), error.capture());
		assertThat(((ReservationException) error.getValue()).code()).isEqualTo(ErrorCode.RATE_LIMITED);
		verify(chain, never()).doFilter(any(), any());
		verify(limiter).tryAcquire(eq("ratelimit:hold-ip:203.0.113.7"), anyDouble(), anyInt());
	}

	@Test
	void holdsAreChargedToTheIpAndTheUser() throws Exception {
		when(limiter.tryAcquire(any(), anyDouble(), anyInt())).thenReturn(ALLOW);

		filter(true).doFilter(holdRequest(), new MockHttpServletResponse(), chain);

		verify(limiter).tryAcquire(eq("ratelimit:hold-ip:203.0.113.7"), anyDouble(), anyInt());
		verify(limiter).tryAcquire(eq("ratelimit:hold:alice"), anyDouble(), anyInt());
		verify(chain).doFilter(any(), any());
	}

	@Test
	void theRaceDemosOwnRequestsSkipOnlyTheIpBucket() throws Exception {
		when(limiter.tryAcquire(any(), anyDouble(), anyInt())).thenReturn(ALLOW);
		MockHttpServletRequest request = holdRequest();
		request.addHeader(InternalRequests.HEADER, internal.token());

		filter(true).doFilter(request, new MockHttpServletResponse(), chain);

		verify(limiter, never()).tryAcquire(startsWith("ratelimit:hold-ip:"), anyDouble(), anyInt());
		verify(limiter).tryAcquire(eq("ratelimit:hold:alice"), anyDouble(), anyInt());
	}

	@Test
	void aForgedInternalHeaderDoesNotSkipTheIpBucket() throws Exception {
		when(limiter.tryAcquire(any(), anyDouble(), anyInt())).thenReturn(ALLOW);
		MockHttpServletRequest request = holdRequest();
		request.addHeader(InternalRequests.HEADER, "guess");

		filter(true).doFilter(request, new MockHttpServletResponse(), chain);

		verify(limiter).tryAcquire(eq("ratelimit:hold-ip:203.0.113.7"), anyDouble(), anyInt());
	}

	@Test
	void withoutIpLimitsOnlyTheUserIsCharged() throws Exception {
		when(limiter.tryAcquire(any(), anyDouble(), anyInt())).thenReturn(ALLOW);

		filter(false).doFilter(holdRequest(), new MockHttpServletResponse(), chain);

		verify(limiter, never()).tryAcquire(startsWith("ratelimit:hold-ip:"), anyDouble(), anyInt());
		verify(limiter).tryAcquire(eq("ratelimit:hold:alice"), anyDouble(), anyInt());
	}

	@Test
	void theRaceEndpointIsChargedToTheIp() throws Exception {
		when(limiter.tryAcquire(any(), anyDouble(), anyInt())).thenReturn(ALLOW);
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/demo/race");
		request.setRemoteAddr("203.0.113.7");

		filter(false).doFilter(request, new MockHttpServletResponse(), chain);

		verify(limiter).tryAcquire(eq("ratelimit:race-ip:203.0.113.7"), eq(0.1), eq(2));
		verify(chain).doFilter(any(), any());
	}

	private RateLimitFilter filter(boolean ipHoldsEnabled) {
		ReservationProperties properties = mock(ReservationProperties.class);
		when(properties.rateLimit()).thenReturn(
				new ReservationProperties.RateLimit(5, 10, ipHoldsEnabled, 10, 20, 0.1, 2));
		return new RateLimitFilter(limiter, properties, internal, resolver);
	}

	private static MockHttpServletRequest holdRequest() {
		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/events/" + UUID.randomUUID() + "/holds");
		request.setRemoteAddr("203.0.113.7");
		request.addHeader("X-User-Id", "alice");
		return request;
	}
}
