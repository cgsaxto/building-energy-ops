package io.github.cgsaxto.energyops.ingestion.domain;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import io.github.cgsaxto.energyops.ingestion.domain.DataQualityChecker.Issue;
import io.github.cgsaxto.energyops.ingestion.domain.DataQualityChecker.IssueType;
import io.github.cgsaxto.energyops.ingestion.domain.DataQualityChecker.Reading;
import io.github.cgsaxto.energyops.shared.time.DublinTime;
import org.junit.jupiter.api.Test;

import static io.github.cgsaxto.energyops.ingestion.domain.ReadingQuality.ACTUAL;
import static io.github.cgsaxto.energyops.ingestion.domain.ReadingQuality.ESTIMATED;
import static org.assertj.core.api.Assertions.assertThat;

class DataQualityCheckerTests {

	private static final LocalDate COMMISSIONED = LocalDate.of(2026, 9, 1);

	private static final LocalDate DAY = LocalDate.of(2026, 10, 13); // demo: Dublin meter gap

	private static final Instant LATER = Instant.parse("2026-12-01T00:00:00Z");

	/** Varying values so no accidental flatline: 1.001, 1.002, ... */
	private static List<Reading> day(LocalDate day, ReadingQuality quality) {
		List<Reading> readings = new ArrayList<>();
		Instant start = DublinTime.startOfDay(day);
		int n = DublinTime.intervalsInDay(day, Duration.ofMinutes(30));
		for (int i = 0; i < n; i++) {
			readings.add(new Reading(start.plus(Duration.ofMinutes(30L * i)), new BigDecimal("1.000").add(BigDecimal.valueOf(i + 1, 3)), quality));
		}
		return readings;
	}

	private static List<Issue> check(List<Reading> readings, LocalDate... evaluate) {
		return DataQualityChecker.check(readings, Set.of(evaluate), COMMISSIONED, LATER);
	}

	@Test
	void completeDayHasNoFindings() {
		assertThat(check(day(DAY, ACTUAL), DAY)).isEmpty();
	}

	@Test
	void tenHourGapIsReportedTwoHoursIsNot() {
		List<Reading> tenHours = new ArrayList<>(day(DAY, ACTUAL));
		tenHours.subList(10, 30).clear(); // 20 intervals = 10 h
		List<Reading> twoHours = new ArrayList<>(day(DAY, ACTUAL));
		twoHours.subList(10, 14).clear(); // exactly 2 h: allowed (ADR-0019's autumn gap is 2 h)

		assertThat(check(tenHours, DAY)).singleElement().satisfies(issue -> {
			assertThat(issue.type()).isEqualTo(IssueType.MISSING_INTERVALS);
			assertThat(issue.detail()).containsEntry("expected", 48).containsEntry("present", 28).containsEntry("missingMinutes", 600L);
		});
		assertThat(check(twoHours, DAY)).isEmpty();
	}

	@Test
	void autumnDayWithTheFourAmbiguousIntervalsMissingIsNotAFinding() {
		LocalDate autumn = LocalDate.of(2026, 10, 25);
		List<Reading> readings = new ArrayList<>(day(autumn, ACTUAL)); // 50 intervals
		readings.subList(2, 6).clear();                                // 46 present, 2 h missing

		assertThat(check(readings, autumn)).isEmpty();
	}

	@Test
	void dayNotYetOverAndCommissioningDayAreNotCheckedForGaps() {
		List<Reading> halfDay = day(DAY, ACTUAL).subList(0, 20);

		assertThat(DataQualityChecker.check(halfDay, Set.of(DAY), COMMISSIONED, DublinTime.startOfDay(DAY).plus(Duration.ofHours(11))))
			.isEmpty();
		assertThat(DataQualityChecker.check(halfDay, Set.of(DAY), DAY, LATER)).isEmpty();
	}

	@Test
	void sixHoursAtTheSameNonZeroValueIsAFlatline() {
		List<Reading> readings = new ArrayList<>(day(DAY, ACTUAL));
		for (int i = 20; i < 32; i++) { // 12 intervals = 6 h at 0.700
			readings.set(i, new Reading(readings.get(i).intervalStart(), new BigDecimal("0.7"), ACTUAL));
		}

		assertThat(check(readings, DAY)).singleElement().satisfies(issue -> {
			assertThat(issue.type()).isEqualTo(IssueType.FLATLINE);
			assertThat(issue.detail()).containsEntry("intervals", 12).containsEntry("kwh", "0.7");
		});
	}

	@Test
	void fiveAndAHalfHoursOrZerosAreNotAFlatline() {
		List<Reading> elevenIntervals = new ArrayList<>(day(DAY, ACTUAL));
		List<Reading> zeros = new ArrayList<>(day(DAY, ACTUAL));
		for (int i = 20; i < 31; i++) { // 11 intervals
			elevenIntervals.set(i, new Reading(elevenIntervals.get(i).intervalStart(), new BigDecimal("0.7"), ACTUAL));
		}
		for (int i = 0; i < 48; i++) {
			zeros.set(i, new Reading(zeros.get(i).intervalStart(), BigDecimal.ZERO, ACTUAL));
		}

		assertThat(check(elevenIntervals, DAY)).isEmpty();
		assertThat(check(zeros, DAY)).isEmpty();
	}

	@Test
	void threeConsecutiveMostlyEstimatedDaysAreAStreakReportedOnTheFirstDay() {
		List<Reading> readings = new ArrayList<>();
		readings.addAll(day(DAY.minusDays(1), ACTUAL));
		readings.addAll(day(DAY, ESTIMATED));
		readings.addAll(day(DAY.plusDays(1), ESTIMATED));
		readings.addAll(day(DAY.plusDays(2), ESTIMATED));

		assertThat(check(readings, DAY.plusDays(2))).singleElement().satisfies(issue -> {
			assertThat(issue.type()).isEqualTo(IssueType.ESTIMATED_STREAK);
			assertThat(issue.day()).isEqualTo(DAY);
			assertThat(issue.detail()).containsEntry("days", 3);
		});
	}

	@Test
	void twoEstimatedDaysOrAStreakNotTouchingTheBatchAreNotReported() {
		List<Reading> twoDays = new ArrayList<>(day(DAY, ESTIMATED));
		twoDays.addAll(day(DAY.plusDays(1), ESTIMATED));
		List<Reading> oldStreak = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			oldStreak.addAll(day(DAY.plusDays(i), ESTIMATED));
		}
		oldStreak.addAll(day(DAY.plusDays(3), ACTUAL));

		assertThat(check(twoDays, DAY.plusDays(1))).isEmpty();
		assertThat(check(oldStreak, DAY.plusDays(3))).isEmpty();
	}
}
