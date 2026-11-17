package io.github.cgsaxto.energyops.analysis.internal;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.github.cgsaxto.energyops.buildings.BuildingDirectory.PlannedActivity;
import io.github.cgsaxto.energyops.ingestion.MeterDataQuery.HourlyConsumption;
import io.github.cgsaxto.energyops.shared.calendar.DayType;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

/**
 * Actual vs expected consumption of one building, ready for charting (UI-02, docs/architecture.md §5). Pure:
 * the inputs are already loaded.
 *
 * <ul>
 * <li>An hour is {@code complete} when every meter-interval has a reading. {@code actualKwh} is the sum of what
 * arrived, so a partial hour is shown but marked.</li>
 * <li>{@code plannedActivity} marks hours inside a planned activity (BLD-06), and days with any, for shading.</li>
 * <li>Expected values and the 95 % band come from the newest analysis that covered the hour, and are null where
 * none did (detection evaluates non-working days only).</li>
 * <li>A day sums its hours (23 or 25 on clock-change days). Its expected value needs every hour of the day.
 * Days get no band: hourly residuals are autocorrelated, so neither summing the hourly bounds nor adding
 * their variances gives a valid daily interval.</li>
 * </ul>
 */
final class ConsumptionSeries {

	enum Granularity {
		HOUR, DAY;

		static Granularity parse(String value) {
			return switch (value.toLowerCase(Locale.ROOT)) {
				case "hour" -> HOUR;
				case "day" -> DAY;
				default -> throw new IllegalArgumentException("granularity must be hour or day");
			};
		}
	}

	/** An hourly expectation as stored in {@code expected_consumption}. */
	record Expected(BigDecimal kwh, BigDecimal lower, BigDecimal upper, boolean lowConfidence) {
	}

	/**
	 * @param start      UTC start of the hour or of the local day
	 * @param localHour  Europe/Dublin hour of day (0-23); null for days
	 * @param lowerKwh   null for days, and where there is no expectation
	 */
	record Point(Instant start, LocalDate localDate, Integer localHour, DayType dayType, boolean plannedActivity,
			BigDecimal actualKwh, boolean complete, BigDecimal expectedKwh, BigDecimal lowerKwh, BigDecimal upperKwh,
			Boolean lowConfidence) {
	}

	private ConsumptionSeries() {
	}

	static List<Point> hourly(LocalDate from, LocalDate to, int meters, Map<Instant, HourlyConsumption> actual,
			Map<Instant, Expected> expected, List<PlannedActivity> activities, OrganisationCalendar calendar) {
		Instant end = DublinTime.startOfDay(to.plusDays(1));
		int intervalsExpected = 2 * meters;
		List<Point> points = new ArrayList<>();
		for (Instant hour = DublinTime.startOfDay(from); hour.isBefore(end); hour = hour.plus(Duration.ofHours(1))) {
			ZonedDateTime local = hour.atZone(DublinTime.ZONE);
			HourlyConsumption a = actual.get(hour);
			Expected e = expected.get(hour);
			Instant h = hour;
			points.add(new Point(hour, local.toLocalDate(), local.getHour(), calendar.dayType(local.toLocalDate()),
					activities.stream().anyMatch(p -> p.covers(h)), a == null ? null : a.kwh(), meters > 0 && a != null && a.intervalsPresent() == intervalsExpected,
					e == null ? null : e.kwh(), e == null ? null : e.lower(), e == null ? null : e.upper(),
					e == null ? null : e.lowConfidence()));
		}
		return points;
	}

	static List<Point> daily(List<Point> hours) {
		List<Point> days = new ArrayList<>();
		int i = 0;
		while (i < hours.size()) {
			LocalDate date = hours.get(i).localDate();
			Instant start = hours.get(i).start();
			BigDecimal actual = null;
			BigDecimal expected = BigDecimal.ZERO;
			boolean complete = true;
			boolean allExpected = true;
			boolean lowConfidence = false;
			boolean planned = false;
			for (; i < hours.size() && hours.get(i).localDate().equals(date); i++) {
				Point h = hours.get(i);
				if (h.actualKwh() != null) {
					actual = actual == null ? h.actualKwh() : actual.add(h.actualKwh());
				}
				complete &= h.complete();
				planned |= h.plannedActivity();
				if (h.expectedKwh() == null) {
					allExpected = false;
				}
				else {
					expected = expected.add(h.expectedKwh());
					lowConfidence |= h.lowConfidence();
				}
			}
			days.add(new Point(start, date, null, hours.get(i - 1).dayType(), planned, actual, complete,
					allExpected ? expected : null, null, null, allExpected ? lowConfidence : null));
		}
		return days;
	}
}
