package io.seatengine.domain;

/**
 * An HTTP response saved under an idempotency key, so a retry can get it back unchanged.
 *
 * @param status      HTTP status code
 * @param contentType the Content-Type header, or null if the response had none
 * @param location    the Location header, or null if the response had none
 * @param body        the JSON body, or null if the response had none
 */
public record StoredResponse(int status, String contentType, String location, String body) {
}
