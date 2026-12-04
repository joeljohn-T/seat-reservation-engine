package io.seatengine.domain;

/** Lifecycle of a hold, stored in {@code hold.status}. */
public enum HoldStatus {
	ACTIVE,
	CONFIRMED,
	EXPIRED,
	RELEASED
}
