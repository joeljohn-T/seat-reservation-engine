package io.seatengine;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Base class for integration tests: boots the whole app on a random port against
 * Testcontainers Postgres and Redis.
 *
 * <p>Every subclass shares the same annotations, so Spring's test-context cache reuses one
 * application context, and therefore one pair of containers, for the whole test run.
 * Adding per-class configuration (for example {@code @MockitoBean}) would create a new context
 * and new containers, so keep that to a minimum.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureRestTestClient
@Import(TestcontainersConfiguration.class)
public abstract class AbstractIntegrationTest {

	@Autowired
	protected RestTestClient client;

}
