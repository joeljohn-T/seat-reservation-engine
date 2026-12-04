package io.seatengine.support;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;

import java.util.Map;
import java.util.Objects;

/**
 * The parts of an HTTP response that an idempotent replay must reproduce, with the JSON body
 * parsed so two bodies compare by content, not by key order or spacing.
 *
 * @param replayed whether the response carried {@code Idempotent-Replayed: true}
 */
public record ApiReply(int status, String contentType, String location, Map<String, Object> body, boolean replayed,
		String retryAfter) {

	private static final ParameterizedTypeReference<Map<String, Object>> JSON_OBJECT = new ParameterizedTypeReference<>() {
	};

	public static ApiReply of(RestTestClient.ResponseSpec response) {
		EntityExchangeResult<Map<String, Object>> result = response.expectBody(JSON_OBJECT).returnResult();
		HttpHeaders headers = result.getResponseHeaders();
		return new ApiReply(result.getStatus().value(), headers.getFirst(HttpHeaders.CONTENT_TYPE),
				headers.getFirst(HttpHeaders.LOCATION), result.getResponseBody(),
				"true".equals(headers.getFirst("Idempotent-Replayed")), headers.getFirst(HttpHeaders.RETRY_AFTER));
	}

	/** The same response apart from the replay marker. */
	public boolean sameAs(ApiReply other) {
		return status == other.status && Objects.equals(contentType, other.contentType)
				&& Objects.equals(location, other.location) && Objects.equals(body, other.body);
	}

	public String code() {
		return body == null ? null : (String) body.get("code");
	}

	public String id() {
		return body == null ? null : (String) body.get("id");
	}
}
