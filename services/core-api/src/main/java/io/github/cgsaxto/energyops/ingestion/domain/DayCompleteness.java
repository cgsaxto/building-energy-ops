package io.github.cgsaxto.energyops.ingestion.domain;

import io.github.cgsaxto.energyops.buildings.Mprn;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import io.github.cgsaxto.energyops.shared.time.DublinTime;

/**
 * Intervals received versus intervals the calendar expects, per meter and local day.
 * The expected count comes from the real day length (46, 48 or 50 half hours), so clock-change days
 * are neither over- nor under-reported (ADR-0019).
 */
public record DayCompleteness(Mprn mprn, LocalDate day, int expected, int present) {

	public int missing() {
		return Math.max(0, expected - present);
	}

	public boolean complete() {
		return present >= expected;
	}

	/** One entry per meter and every local day between that meter's first and last reading, inclusive. */
	public static List<DayCompleteness> of(Collection<ParsedReading> readings) {
		Map<Mprn, Map<LocalDate, Long>> counts = readings.stream()
			.collect(Collectors.groupingBy(ParsedReading::mprn,
					Collectors.groupingBy(ParsedReading::localDay, TreeMap::new, Collectors.counting())));
		List<DayCompleteness> result = new ArrayList<>();
		counts.forEach((mprn, perDay) -> {
			TreeMap<LocalDate, Long> days = (TreeMap<LocalDate, Long>) perDay;
			for (LocalDate day = days.firstKey(); !day.isAfter(days.lastKey()); day = day.plusDays(1)) {
				result.add(new DayCompleteness(mprn, day, DublinTime.intervalsInDay(day, MeterFileParser.INTERVAL),
						days.getOrDefault(day, 0L).intValue()));
			}
		});
		result.sort(Comparator.comparing((DayCompleteness d) -> d.mprn().value()).thenComparing(DayCompleteness::day));
		return result;
	}
}
