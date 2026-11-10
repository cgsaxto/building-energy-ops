package io.github.cgsaxto.energyops.ingestion.domain;

import java.time.Instant;
import java.util.Optional;

import io.github.cgsaxto.energyops.ingestion.domain.ResendPolicy.PreviousImport;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ResendPolicyTests {

	private static final Instant MON = Instant.parse("2026-10-05T05:00:00Z");

	private static final Optional<PreviousImport> IMPORTED_MON = Optional.of(new PreviousImport(MON));

	@Test
	void newContentIsNeverADuplicate() {
		assertThat(ResendPolicy.isDuplicate(Optional.empty(), false, MON)).isFalse();
	}

	@Test
	void plainResendIsADuplicateEvenThoughItsReceiveTimeIsLater() {
		assertThat(ResendPolicy.isDuplicate(IMPORTED_MON, false, MON.plusSeconds(86_400))).isTrue();
	}

	@Test
	void explicitSameOrOlderVersionIsADuplicate() {
		assertThat(ResendPolicy.isDuplicate(IMPORTED_MON, true, MON)).isTrue();
		assertThat(ResendPolicy.isDuplicate(IMPORTED_MON, true, MON.minusSeconds(1))).isTrue();
	}

	@Test
	void explicitNewerVersionIsARepublicationNotADuplicate() {
		assertThat(ResendPolicy.isDuplicate(IMPORTED_MON, true, MON.plusSeconds(1))).isFalse();
	}
}
