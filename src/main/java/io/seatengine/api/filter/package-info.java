/**
 * Servlet filters that run before the controllers, in this order: a request id for the logs
 * ({@link io.seatengine.api.filter.RequestIdFilter}), per-user rate limiting of hold requests and
 * Idempotency-Key handling of the POST endpoints that change state.
 */
package io.seatengine.api.filter;
