package io.seatengine.api;

import io.seatengine.config.ReservationProperties;
import io.seatengine.domain.ErrorCode;
import io.seatengine.domain.ReservationException;
import io.seatengine.service.DemoService;
import io.seatengine.service.EventService;
import io.seatengine.service.VenueService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The production switches for admin endpoints, checked without starting the whole application. */
class AdminEndpointsSwitchTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
			.withBean(VenueService.class, () -> mock(VenueService.class))
			.withBean(EventService.class, () -> mock(EventService.class))
			.withUserConfiguration(VenueController.class, EventAdminController.class);

	@Test
	void seedingEndpointsExistByDefault() {
		runner.run(context -> {
			assertThat(context).hasSingleBean(VenueController.class);
			assertThat(context).hasSingleBean(EventAdminController.class);
		});
	}

	@Test
	void seedingEndpointsDisappearWhenTheAdminApiIsOff() {
		runner.withPropertyValues("reservation.admin-api.enabled=false").run(context -> {
			assertThat(context).doesNotHaveBean(VenueController.class);
			assertThat(context).doesNotHaveBean(EventAdminController.class);
		});
	}

	@Test
	void demoResetIsTurnedOffWithoutAnAdminToken() {
		DemoService demo = mock(DemoService.class);
		ReservationProperties properties = mock(ReservationProperties.class);
		when(properties.demo()).thenReturn(new ReservationProperties.Demo(true, "Live demo", Duration.ofMinutes(30), "", 50));
		AdminDemoController controller = new AdminDemoController(demo, properties);

		assertThatThrownBy(() -> controller.reset("anything"))
				.isInstanceOfSatisfying(ReservationException.class,
						e -> assertThat(e.code()).isEqualTo(ErrorCode.ADMIN_DISABLED));
		verifyNoInteractions(demo);
	}
}
