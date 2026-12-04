package io.seatengine.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.jdbc.support.SQLExceptionTranslator;

import javax.sql.DataSource;
import java.sql.SQLException;

/**
 * JdbcTemplate with an exception translator that recognises Postgres' lock errors.
 *
 * <p>Spring's default translator doesn't map Postgres SQL state 55P03 (lock_timeout) to a
 * lock exception, so it would surface as a generic 500. Mapping both lock errors explicitly
 * lets the API answer 503 CONTENTION with Retry-After for them.
 */
@Configuration(proxyBeanMethods = false)
public class JdbcConfig {

	/** Postgres SQL state: a lock wasn't granted within lock_timeout. */
	static final String LOCK_NOT_AVAILABLE = "55P03";
	/** Postgres SQL state: this transaction was chosen as the victim to break a deadlock. */
	static final String DEADLOCK_DETECTED = "40P01";

	@Bean
	JdbcTemplate jdbcTemplate(DataSource dataSource) {
		JdbcTemplate jdbc = new JdbcTemplate(dataSource);
		jdbc.setExceptionTranslator(new PostgresLockErrorTranslator());
		return jdbc;
	}

	static class PostgresLockErrorTranslator implements SQLExceptionTranslator {

		private final SQLExceptionTranslator fallback = new SQLExceptionSubclassTranslator();

		@Override
		public DataAccessException translate(String task, String sql, SQLException ex) {
			String message = task + "; " + ex.getMessage();
			if (LOCK_NOT_AVAILABLE.equals(ex.getSQLState())) {
				return new CannotAcquireLockException(message, ex);
			}
			if (DEADLOCK_DETECTED.equals(ex.getSQLState())) {
				return new PessimisticLockingFailureException(message, ex);
			}
			return fallback.translate(task, sql, ex);
		}
	}
}
