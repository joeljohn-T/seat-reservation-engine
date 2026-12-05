package io.seatengine.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.seatengine.config.DatabaseUrlEnvironmentPostProcessor.toDatasourceProperties;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DatabaseUrlEnvironmentPostProcessorTest {

	@Test
	void neonStyleUrlKeepsItsParametersAndDecodesThePassword() {
		Map<String, Object> props = toDatasourceProperties(
				"postgresql://app_user:p%40ss%2Fword@ep-cool-name-123.eu-central-1.aws.neon.tech/seats?sslmode=require&channel_binding=require");

		assertThat(props).containsEntry("spring.datasource.url",
				"jdbc:postgresql://ep-cool-name-123.eu-central-1.aws.neon.tech:5432/seats?sslmode=require&channel_binding=require");
		assertThat(props).containsEntry("spring.datasource.username", "app_user");
		assertThat(props).containsEntry("spring.datasource.password", "p@ss/word");
	}

	@Test
	void tlsIsRequiredWhenTheUrlDoesNotSay() {
		assertThat(toDatasourceProperties("postgres://u:pw@db.example.com:6543/app"))
				.containsEntry("spring.datasource.url", "jdbc:postgresql://db.example.com:6543/app?sslmode=require");
		assertThat(toDatasourceProperties("postgres://u:pw@db.example.com/app?connect_timeout=10"))
				.containsEntry("spring.datasource.url",
						"jdbc:postgresql://db.example.com:5432/app?connect_timeout=10&sslmode=require");
	}

	@Test
	void aJdbcUrlIsUsedAsIs() {
		assertThat(toDatasourceProperties("jdbc:postgresql://localhost:5432/seats"))
				.containsExactly(Map.entry("spring.datasource.url", "jdbc:postgresql://localhost:5432/seats"));
	}

	@Test
	void anyOtherSchemeFailsAtStartup() {
		assertThatThrownBy(() -> toDatasourceProperties("mysql://u:p@host/db"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("DATABASE_URL");
	}
}
