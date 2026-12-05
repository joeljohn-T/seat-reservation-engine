package io.seatengine.api.filter;

import io.seatengine.api.HoldController;
import io.seatengine.service.IdempotencyService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IdempotencyFilterTest {

	/**
	 * Found by the Phase 7 load test: with the connection pool exhausted, the claim's INSERT
	 * failed with CannotGetJdbcConnectionException, which escaped the filter as a bare 500. It
	 * must go to the shared exception handler instead (which answers 503 CONTENTION, see
	 * ProblemDetailsHandlerTest), and the request must not run.
	 */
	@Test
	void sendsAnInfrastructureFailureDuringTheClaimToTheSharedErrorHandler() throws Exception {
		IdempotencyService idempotency = mock(IdempotencyService.class);
		CannotGetJdbcConnectionException noConnection = new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection");
		when(idempotency.claim(anyString(), anyString(), anyString())).thenThrow(noConnection);
		HandlerExceptionResolver resolver = mock(HandlerExceptionResolver.class);
		when(resolver.resolveException(any(), any(), any(), any())).thenReturn(new ModelAndView());
		IdempotencyFilter filter = new IdempotencyFilter(idempotency, resolver);

		MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/holds/42/confirm");
		request.addHeader(HoldController.USER_HEADER, "user-1");
		request.addHeader(IdempotencyFilter.HEADER, "key-1");
		MockHttpServletResponse response = new MockHttpServletResponse();
		AtomicBoolean ran = new AtomicBoolean();

		filter.doFilter(request, response, (req, res) -> ran.set(true));

		assertThat(ran).isFalse();
		verify(resolver).resolveException(same(request), same(response), any(), isA(CannotGetJdbcConnectionException.class));
	}
}
