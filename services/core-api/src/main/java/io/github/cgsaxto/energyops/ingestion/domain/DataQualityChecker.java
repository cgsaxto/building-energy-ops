package io.github.cgsaxto.energyops.ingestion.domain;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import io.github.cgsaxto.energyops.shared.time.DublinTime;

/**
 * Per-meter data-quality checks at native resolution (DQ-01, ADR-0004). Pure: the caller passes the
 * meter's effective readings and which days to evaluate.
 *
 * <p>Negative values are not checked here: they are rejected at parse time, can't be stored
 * ({@code kwh >= 0}) and appear in the import report.
 */
public final class DataQualityChecker {

	/** More than this much missing in a day is a finding (DQ-01: "> 2 h"). */
	public static final Duration MAX_MISSING_PER_DAY = Duration.ofHours(2);

	/** At least this long at the same non-zero value is a flatline (DQ-01: "≥ 6 h"). */
	public static final Duration MIN_FLATLINE = Duration.ofHours(6);

	/** At least this many consecutive mostly-estimated days (DQ-01: "≥ 3 consecutive days"). */
	public static final int MIN_ESTIMATED_DAYS = 3;

	private static final Duration INTERVAL = MeterFileParser.INTERVAL;

	public enum IssueType {
		MISSING_INTERVALS, FLATLINE, ESTIMATED_STREAK
	}

	/** An effective reading of the meter. */
	public record Reading(Instant intervalStart, BigDecimal kwh, ReadingQuality quality) {
	}

	/** A finding for one meter; {@code day} is the day it is reported on (a streak's first day). */
	public record Issue(IssueType type, LocalDate day, Map<String, Object> detail) {
	}

	private DataQualityChecker() {
	}

	/**
	 * @param readings     effective readings for at least {@code evaluate} plus the
	 *                     {@value #MIN_ESTIMATED_DAYS} days before it
	 * @param evaluate     local days touched by the batch
	 * @param firstDayEver the meter's first day with any reading; never checked for missing data (commissioning)
	 * @param dataCutoff   when the source produced the data; days not over by then aren't checked for gaps
	 */
	public static List<Issue> check(Collection<Reading> readings, Set<LocalDate> evaluate, LocalDate firstDayEver,
			Instant dataCutoff) {
		Map<LocalDate, List<Reading>> byDay = readings.stream()
			.sorted(Comparator.comparing(Reading::intervalStart))
			.collect(Collectors.groupingBy(r -> DublinTime.localDate(r.intervalStart()), TreeMap::new, Collectors.toList()));
		List<Issue> issues = new ArrayList<>();
		for (LocalDate day : new TreeSet<>(evaluate)) {
			List<Reading> dayReadings = byDay.getOrDefault(day, List.of());
			missing(day, dayReadings, firstDayEver, dataCutoff).ifPresent(issues::add);
			flatline(day, dayReadings).ifPresent(issues::add);
		}
		issues.addAll(estimatedStreaks(byDay, evaluate));
		return List.copyOf(issues);
	}

	private static java.util.Optional<Issue> missing(LocalDate day, List<Reading> dayReadings, LocalDate firstDayEver,
			Instant dataCutoff) {
		boolean dayIsOver = !DublinTime.startOfDay(day.plusDays(1)).isAfter(dataCutoff);
		if (!day.isAfter(firstDayEver) || !dayIsOver) {
			return java.util.Optional.empty();
		}
		int expected = DublinTime.intervalsInDay(day, INTERVAL);
		int present = dayReadings.size();
		Duration missing = INTERVAL.multipliedBy(Math.max(0, expected - present));
		if (missing.compareTo(MAX_MISSING_PER_DAY) <= 0) {
			return java.util.Optional.empty();
		}
		Map<String, Object> detail = new LinkedHashMap<>();
		detail.put("expected", expected);
		detail.put("present", present);
		detail.put("missingMinutes", missing.toMinutes());
		return java.util.Optional.of(new Issue(IssueType.MISSING_INTERVALS, day, detail));
	}

	private static java.util.Optional<Issue> flatline(LocalDate day, List<Reading> dayReadings) {
		int needed = Math.toIntExact(MIN_FLATLINE.dividedBy(INTERVAL));
		int bestLength = 0;
		Reading bestStart = null;
		int runLength = 0;
		Reading runStart = null;
		Reading previous = null;
		for (Reading r : dayReadings) {
			boolean continues = previous != null && r.kwh().signum() > 0
					&& r.kwh().compareTo(previous.kwh()) == 0
					&& r.intervalStart().equals(previous.intervalStart().plus(INTERVAL));
			if (continues) {
				runLength++;
			}
			else {
				runLength = r.kwh().signum() > 0 ? 1 : 0;
				runStart = r;
			}
			if (runLength > bestLength) {
				bestLength = runLength;
				bestStart = runStart;
			}
			previous = r;
		}
		if (bestLength < needed) {
			return java.util.Optional.empty();
		}
		Map<String, Object> detail = new LinkedHashMap<>();
		detail.put("from", bestStart.intervalStart().toString());
		detail.put("to", bestStart.intervalStart().plus(INTERVAL.multipliedBy(bestLength)).toString());
		detail.put("kwh", bestStart.kwh().stripTrailingZeros().toPlainString());
		detail.put("intervals", bestLength);
		return java.util.Optional.of(new Issue(IssueType.FLATLINE, day, detail));
	}

	/** Streaks of days where more than half of the present intervals are estimated, touching an evaluated day. */
	private static List<Issue> estimatedStreaks(Map<LocalDate, List<Reading>> byDay, Set<LocalDate> evaluate) {
		List<Issue> issues = new ArrayList<>();
		LocalDate streakStart = null;
		int length = 0;
		boolean touchesEvaluated = false;
		LocalDate expectedNext = null;
		for (Map.Entry<LocalDate, List<Reading>> entry : byDay.entrySet()) {
			LocalDate day = entry.getKey();
			long estimated = entry.getValue().stream().filter(r -> r.quality() == ReadingQuality.ESTIMATED).count();
			boolean mostlyEstimated = estimated * 2 > entry.getValue().size();
			boolean consecutive = day.equals(expectedNext);
			if (mostlyEstimated && consecutive && streakStart != null) {
				length++;
				touchesEvaluated |= evaluate.contains(day);
			}
			else {
				closeStreak(streakStart, length, touchesEvaluated, issues);
				streakStart = mostlyEstimated ? day : null;
				length = mostlyEstimated ? 1 : 0;
				touchesEvaluated = mostlyEstimated && evaluate.contains(day);
			}
			expectedNext = day.plusDays(1);
		}
		closeStreak(streakStart, length, touchesEvaluated, issues);
		return issues;
	}

	private static void closeStreak(LocalDate start, int length, boolean touchesEvaluated, List<Issue> issues) {
		if (start != null && length >= MIN_ESTIMATED_DAYS && touchesEvaluated) {
			issues.add(new Issue(IssueType.ESTIMATED_STREAK, start, Map.of("days", length)));
		}
	}
}
