package io.seatengine.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class HoldTest {

	private static final Instant EXPIRES = Instant.parse("2030-01-01T12:10:00Z");

	private static Hold hold(HoldStatus status) {
		return new Hold(UUID.randomUUID(), UUID.randomUUID(), "u1", status, EXPIRES, List.of("A-1"));
	}

	@Test
	void activeHoldBeforeExpiryIsActiveWithRemainingSeconds() {
		Instant now = EXPIRES.minusSeconds(90);

		assertThat(hold(HoldStatus.ACTIVE).effectiveStatus(now)).isEqualTo(HoldStatus.ACTIVE);
		assertThat(hold(HoldStatus.ACTIVE).secondsRemaining(now)).isEqualTo(90);
	}

	@Test
	void activeHoldPastExpiryIsReportedExpiredBeforeTheSweeperRuns() {
		assertThat(hold(HoldStatus.ACTIVE).effectiveStatus(EXPIRES)).isEqualTo(HoldStatus.EXPIRED);
		assertThat(hold(HoldStatus.ACTIVE).effectiveStatus(EXPIRES.plusSeconds(1))).isEqualTo(HoldStatus.EXPIRED);
		assertThat(hold(HoldStatus.ACTIVE).secondsRemaining(EXPIRES.plusSeconds(1))).isZero();
	}

	@Test
	void finishedHoldsKeepTheirStatusAndHaveNoTimeLeft() {
		Instant now = EXPIRES.minusSeconds(60);
		for (HoldStatus status : List.of(HoldStatus.RELEASED, HoldStatus.CONFIRMED, HoldStatus.EXPIRED)) {
			assertThat(hold(status).effectiveStatus(now)).isEqualTo(status);
			assertThat(hold(status).secondsRemaining(now)).isZero();
		}
	}

	@Test
	void ownershipIsByExactUserId() {
		assertThat(hold(HoldStatus.ACTIVE).isOwnedBy("u1")).isTrue();
		assertThat(hold(HoldStatus.ACTIVE).isOwnedBy("u2")).isFalse();
	}
}
