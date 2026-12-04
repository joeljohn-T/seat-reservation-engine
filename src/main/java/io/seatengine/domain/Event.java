package io.seatengine.domain;

import java.time.Instant;
import java.util.UUID;

/** An event at a venue, as stored in the {@code event} table. */
public record Event(UUID id, UUID venueId, String name, Instant startsAt, EventStatus status) {
}
