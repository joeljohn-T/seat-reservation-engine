package io.seatengine.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lets the app take its database from one {@code DATABASE_URL} environment variable, the form
 * hosted Postgres providers (Neon, Heroku, Render) hand out:
 * {@code postgresql://user:password@host:5432/dbname?sslmode=require}.
 *
 * <p>Spring Boot can't use that string directly: the JDBC driver wants
 * {@code jdbc:postgresql://host:5432/dbname?...} with the user name and password given
 * separately. This runs before the application starts, splits the URL into
 * {@code spring.datasource.url}, {@code .username} and {@code .password}, and adds
 * {@code sslmode=require} when the URL doesn't say, so the connection is always encrypted.
 *
 * <p>When {@code DATABASE_URL} isn't set (local runs, tests) nothing changes. When it is set,
 * it wins over {@code application.yml}. Registered in {@code META-INF/spring.factories}.
 */
public class DatabaseUrlEnvironmentPostProcessor implements EnvironmentPostProcessor {

	static final String VARIABLE = "DATABASE_URL";

	@Override
	public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
		String url = environment.getProperty(VARIABLE);
		if (url == null || url.isBlank()) {
			return;
		}
		environment.getPropertySources().addFirst(new MapPropertySource("databaseUrl", toDatasourceProperties(url.trim())));
	}

	/**
	 * Converts a {@code postgres://} or {@code postgresql://} URL into Spring datasource
	 * properties. A URL that is already a JDBC URL is used as is.
	 *
	 * @throws IllegalArgumentException for any other scheme, so a typo fails at startup
	 */
	static Map<String, Object> toDatasourceProperties(String url) {
		Map<String, Object> properties = new LinkedHashMap<>();
		if (url.startsWith("jdbc:")) {
			properties.put("spring.datasource.url", url);
			return properties;
		}
		URI uri = URI.create(url);
		if (!"postgres".equals(uri.getScheme()) && !"postgresql".equals(uri.getScheme())) {
			throw new IllegalArgumentException(VARIABLE + " must start with postgres://, postgresql:// or jdbc:");
		}
		int port = uri.getPort() == -1 ? 5432 : uri.getPort();
		String query = uri.getRawQuery();
		if (query == null || query.isBlank()) {
			query = "sslmode=require";
		} else if (!query.contains("sslmode=")) {
			query = query + "&sslmode=require";
		}
		properties.put("spring.datasource.url",
				"jdbc:postgresql://" + uri.getHost() + ":" + port + uri.getRawPath() + "?" + query);
		String userInfo = uri.getRawUserInfo();
		if (userInfo != null) {
			int colon = userInfo.indexOf(':');
			String user = colon < 0 ? userInfo : userInfo.substring(0, colon);
			properties.put("spring.datasource.username", decode(user));
			if (colon >= 0) {
				properties.put("spring.datasource.password", decode(userInfo.substring(colon + 1)));
			}
		}
		return properties;
	}

	private static String decode(String part) {
		return URLDecoder.decode(part.replace("+", "%2B"), StandardCharsets.UTF_8);
	}
}
