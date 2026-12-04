package io.seatengine.domain;

import java.time.Instant;

/** A hold plus the database time at which it was read, for lazy expiry checks. */
public record HoldSnapshot(Hold hold, Instant now) {
}
