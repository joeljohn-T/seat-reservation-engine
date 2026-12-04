package io.seatengine.strategy;

import io.seatengine.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PessimisticSeatHoldStrategyIntegrationTest extends AbstractIntegrationTest {

	@Autowired
	private PessimisticSeatHoldStrategy strategy;

	@Autowired
	private DataSource dataSource;

	@Test
	void givesUpAfterLockTimeoutInsteadOfWaitingForever() throws Exception {
		UUID eventId = createEvent(createVenue(1, 2).id()).id();

		// Another transaction holds the row lock on R0-1 and doesn't finish.
		try (Connection blocker = dataSource.getConnection()) {
			blocker.setAutoCommit(false);
			try (PreparedStatement lock = blocker.prepareStatement(
					"SELECT 1 FROM event_seat WHERE event_id = ? AND seat_id = 'R0-1' FOR UPDATE")) {
				lock.setObject(1, eventId);
				lock.executeQuery();
			}

			long start = System.nanoTime();
			assertThatThrownBy(() -> strategy.tryHold(eventId, "alice", List.of("R0-1", "R0-2"), Duration.ofMinutes(10)))
					.isInstanceOf(PessimisticLockingFailureException.class);
			Duration waited = Duration.ofNanos(System.nanoTime() - start);

			assertThat(waited).isBetween(Duration.ofMillis(1500), Duration.ofSeconds(5));
			blocker.rollback();
		}

		// Nothing was half-applied, and once the lock is gone the same request succeeds.
		Integer held = jdbc.queryForObject("SELECT count(*) FROM event_seat WHERE event_id = ? AND status = 'HELD'",
				Integer.class, eventId);
		assertThat(held).isZero();
		assertThat(strategy.tryHold(eventId, "alice", List.of("R0-1", "R0-2"), Duration.ofMinutes(10)))
				.isInstanceOf(HoldResult.Held.class);
	}
}
