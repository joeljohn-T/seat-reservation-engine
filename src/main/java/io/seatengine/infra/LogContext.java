package io.seatengine.infra;

import org.slf4j.MDC;

import java.util.UUID;

/**
 * The id that ties log lines together. Every line written while a request (or a background
 * job run) is in progress carries it as the {@code requestId} field of the JSON log, so
 * {@code requestId = "..."} in a log search shows everything that one request did.
 *
 * <p>The id lives in SLF4J's MDC, which is a ThreadLocal. That is correct here: a request is
 * handled from start to end on one thread (a virtual thread, when they are enabled), and the
 * code that sets the id always removes it in a {@code finally} / try-with-resources, so an id
 * never leaks into the next task that runs on the same thread.
 */
public final class LogContext {

	/** MDC key, and therefore the field name in the JSON log. */
	public static final String REQUEST_ID = "requestId";

	private LogContext() {
	}

	/**
	 * Gives one run of a background job its own id, e.g. {@code sweep-3f2a...}, removed again
	 * when the returned handle is closed. Use with try-with-resources.
	 */
	public static MDC.MDCCloseable backgroundJob(String jobName) {
		return MDC.putCloseable(REQUEST_ID, jobName + "-" + UUID.randomUUID());
	}
}
