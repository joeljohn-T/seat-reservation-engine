package io.seatengine;

import org.springframework.boot.SpringApplication;

public class TestSeatReservationEngineApplication {

	public static void main(String[] args) {
		SpringApplication.from(SeatReservationEngineApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
