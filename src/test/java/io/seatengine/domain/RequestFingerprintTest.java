package io.seatengine.domain;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class RequestFingerprintTest {

	private static final String PATH = "/api/v1/events/e1/holds";
	private static final byte[] BODY = "{\"seatIds\":[\"A-1\"]}".getBytes(StandardCharsets.UTF_8);

	@Test
	void sameRequestGivesTheSameSha256Hex() {
		String first = RequestFingerprint.of("POST", PATH, BODY);

		assertThat(RequestFingerprint.of("POST", PATH, BODY.clone())).isEqualTo(first);
		assertThat(first).hasSize(64).matches("[0-9a-f]+");
	}

	@Test
	void differentBodyGivesADifferentHash() {
		byte[] otherSeat = "{\"seatIds\":[\"A-2\"]}".getBytes(StandardCharsets.UTF_8);

		assertThat(RequestFingerprint.of("POST", PATH, otherSeat)).isNotEqualTo(RequestFingerprint.of("POST", PATH, BODY));
	}

	@Test
	void bodyIsComparedByteForByteSoWhitespaceCounts() {
		byte[] spaced = "{ \"seatIds\": [\"A-1\"] }".getBytes(StandardCharsets.UTF_8);

		assertThat(RequestFingerprint.of("POST", PATH, spaced)).isNotEqualTo(RequestFingerprint.of("POST", PATH, BODY));
	}

	@Test
	void pathAndMethodArePartOfTheHash() {
		String hold = RequestFingerprint.of("POST", PATH, new byte[0]);

		assertThat(RequestFingerprint.of("POST", "/api/v1/holds/h1/confirm", new byte[0])).isNotEqualTo(hold);
		assertThat(RequestFingerprint.of("PUT", PATH, new byte[0])).isNotEqualTo(hold);
	}

	@Test
	void separatorKeepsPathAndBodyApart() {
		// Without a separator, path "/a" + body "b/c" would hash like path "/ab" + body "/c".
		assertThat(RequestFingerprint.of("POST", "/a", "b/c".getBytes(StandardCharsets.UTF_8)))
				.isNotEqualTo(RequestFingerprint.of("POST", "/ab", "/c".getBytes(StandardCharsets.UTF_8)));
	}
}
