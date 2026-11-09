package io.github.cgsaxto.energyops.shared.time;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class DublinTimeTests {

	private static final Duration HALF_HOUR = Duration.ofMinutes(30);

	@ParameterizedTest(name = "{0} has {1} half-hour intervals")
	@CsvSource({
			"2026-03-29, 46", // Irish Summer Time starts
			"2026-06-01, 48",
			"2026-10-25, 50", // Irish Summer Time ends
			"2025-10-26, 50",
	})
	void intervalsPerDay(LocalDate date, int expected) {
		assertThat(DublinTime.intervalsInDay(date, HALF_HOUR)).isEqualTo(expected);
	}

	@Test
	void autumnRepeatedHourIsAmbiguousWithBothOffsetsInOrder() {
		LocalTimeResolution resolution = DublinTime.resolve(LocalDateTime.of(2025, 10, 26, 1, 30));

		assertThat(resolution).isInstanceOfSatisfying(LocalTimeResolution.Ambiguous.class, ambiguous ->
				assertThat(ambiguous.offsets()).containsExactly(ZoneOffset.ofHours(1), ZoneOffset.UTC));
	}

	@Test
	void springGapIsNonexistent() {
		assertThat(DublinTime.resolve(LocalDateTime.of(2025, 3, 30, 1, 30)))
			.isInstanceOf(LocalTimeResolution.Nonexistent.class);
	}

	@ParameterizedTest(name = "end {0} -> unique instant {1}")
	@CsvSource({
			"2025-03-30T02:00, 2025-03-30T01:00:00Z", // first wall time after the spring gap is IST
			"2025-10-26T02:00, 2025-10-26T02:00:00Z", // after the repeated hour: GMT
			"2025-10-26T00:30, 2025-10-25T23:30:00Z", // before the repeated hour: IST
			"2025-10-28T00:00, 2025-10-28T00:00:00Z", // winter: GMT
	})
	void uniqueWallTimesResolve(LocalDateTime wallTime, Instant expected) {
		assertThat(DublinTime.resolve(wallTime)).isEqualTo(new LocalTimeResolution.Unique(expected));
	}

	@Test
	void localDateOfInstantUsesIrishTime() {
		// 23:30 UTC on 31 Mar 2026 is 00:30 IST on 1 Apr.
		assertThat(DublinTime.localDate(Instant.parse("2026-03-31T23:30:00Z"))).isEqualTo(LocalDate.of(2026, 4, 1));
	}
}
