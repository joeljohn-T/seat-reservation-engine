package io.seatengine.api.filter;

import io.seatengine.infra.LogContext;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestIdFilterTest {

	private final RequestIdFilter filter = new RequestIdFilter();

	@Test
	void keepsASafeIncomingIdAndLogsWithItOnlyWhileTheRequestRuns() throws Exception {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/holds/1");
		request.addHeader(RequestIdFilter.HEADER, "client-id_1.2");
		MockHttpServletResponse response = new MockHttpServletResponse();
		AtomicReference<String> duringRequest = new AtomicReference<>();

		filter.doFilter(request, response, (req, res) -> duringRequest.set(MDC.get(LogContext.REQUEST_ID)));

		assertThat(duringRequest).hasValue("client-id_1.2");
		assertThat(response.getHeader(RequestIdFilter.HEADER)).isEqualTo("client-id_1.2");
		assertThat(MDC.get(LogContext.REQUEST_ID)).isNull();
	}

	@Test
	void generatesANewIdWhenTheHeaderIsMissingOrUnsafe() {
		assertThat(UUID.fromString(RequestIdFilter.requestIdFrom(null))).isNotNull();
		assertThat(RequestIdFilter.requestIdFrom("")).hasSize(36);
		assertThat(RequestIdFilter.requestIdFrom("evil\n{\"level\":\"ERROR\"}")).hasSize(36);
		assertThat(RequestIdFilter.requestIdFrom("a".repeat(65))).hasSize(36);
		assertThat(RequestIdFilter.requestIdFrom("a".repeat(64))).isEqualTo("a".repeat(64));
	}

	@Test
	void removesTheIdEvenWhenTheRequestFails() {
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/holds/1");

		assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
			throw new ServletException("boom");
		})).isInstanceOf(ServletException.class);

		assertThat(MDC.get(LogContext.REQUEST_ID)).isNull();
	}
}
