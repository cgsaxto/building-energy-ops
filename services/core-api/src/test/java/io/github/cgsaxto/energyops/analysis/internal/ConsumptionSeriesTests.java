package io.github.cgsaxto.energyops.analysis.internal;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Expected;
import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Granularity;
import io.github.cgsaxto.energyops.analysis.internal.ConsumptionSeries.Point;
import io.github.cgsaxto.energyops.ingestion.MeterDataQuery.HourlyConsumption;
import io.github.cgsaxto.energyops.shared.calendar.DayType;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class ConsumptionSeriesTests {

	static final OrganisationCalendar CALENDAR = OrganisationCalendar.irish();

	static final LocalDate SAT = LocalDate.of(2026, 10, 24);

	static final LocalDate SUN = LocalDate.of(2026, 10, 25); // clocks go back: 25 hours

	@Test
	void hoursFollowLocalDaysIncludingTheClockChange() {
		List<Point> hours = ConsumptionSeries.hourly(SAT, SUN, 1, Map.of(), Map.of(), List.of(), CALENDAR);

		assertThat(hours).hasSize(24 + 25);
		assertThat(hours.getFirst().start()).isEqualTo(Instant.parse("2026-10-23T23:00:00Z")); // 00:00 IST
		assertThat(hours.getLast().start()).isEqualTo(Instant.parse("2026-10-25T23:00:00Z")); // 23:00 GMT
		assertThat(hours.stream().filter(h -> h.localDate().equals(SUN) && h.localHour() == 1)).hasSize(2);
		assertThat(hours).allSatisfy(h -> assertThat(h.dayType()).isEqualTo(DayType.NON_WORKING));
	}

	@Test
	void anHourIsCompleteOnlyWithEveryMeterInterval() {
		Instant first = DublinTime.startOfDay(SAT);
		Instant second = first.plusSeconds(3600);
		Map<Instant, HourlyConsumption> actual = Map.of(first, new HourlyConsumption(new BigDecimal("4.000"), 4, 0),
				second, new HourlyConsumption(new BigDecimal("1.500"), 3, 0));

		List<Point> hours = ConsumptionSeries.hourly(SAT, SAT, 2, actual, Map.of(), List.of(), CALENDAR);

		assertThat(hours.get(0).complete()).isTrue();
		assertThat(hours.get(1).complete()).isFalse();
		assertThat(hours.get(1).actualKwh()).isEqualByComparingTo("1.5"); // partial, shown but marked
		assertThat(hours.get(2).actualKwh()).isNull();
		assertThat(hours.get(2).complete()).isFalse();
	}

	@Test
	void expectationsAreNullWhereNoAnalysisCoveredTheHour() {
		Instant hour = DublinTime.startOfDay(SAT);
		Map<Instant, Expected> expected = Map.of(hour, expected("2.0", false));

		List<Point> hours = ConsumptionSeries.hourly(SAT, SAT, 1, Map.of(), expected, List.of(), CALENDAR);

		assertThat(hours.get(0).expectedKwh()).isEqualByComparingTo("2.0");
		assertThat(hours.get(0).lowerKwh()).isEqualByComparingTo("1.0");
		assertThat(hours.get(0).upperKwh()).isEqualByComparingTo("3.0");
		assertThat(hours.get(1).expectedKwh()).isNull();
		assertThat(hours.get(1).lowConfidence()).isNull();
	}

	@Test
	void daysSumTheirHoursAndNeedEveryHourForAnExpectation() {
		Map<Instant, HourlyConsumption> actual = new HashMap<>();
		Map<Instant, Expected> expected = new HashMap<>();
		for (Point h : ConsumptionSeries.hourly(SAT, SUN, 1, Map.of(), Map.of(), List.of(), CALENDAR)) {
			actual.put(h.start(), new HourlyConsumption(BigDecimal.ONE, 2, 0));
			if (h.localDate().equals(SUN)) {
				expected.put(h.start(), expected("2.0", h.localHour() == 3));
			}
		}
		expected.put(DublinTime.startOfDay(SAT), expected("2.0", false)); // one hour of Saturday only

		List<Point> days = ConsumptionSeries.daily(ConsumptionSeries.hourly(SAT, SUN, 1, actual, expected, List.of(), CALENDAR));

		assertThat(days).extracting(Point::localDate).containsExactly(SAT, SUN);
		Point sat = days.get(0);
		Point sun = days.get(1);
		assertThat(sat.start()).isEqualTo(DublinTime.startOfDay(SAT));
		assertThat(sat.actualKwh()).isEqualByComparingTo("24");
		assertThat(sat.complete()).isTrue();
		assertThat(sat.expectedKwh()).isNull(); // 1 of 24 hours isn't a daily expectation
		assertThat(sun.actualKwh()).isEqualByComparingTo("25");
		assertThat(sun.expectedKwh()).isEqualByComparingTo("50");
		assertThat(sun.lowConfidence()).isTrue();
		assertThat(days).allSatisfy(d -> {
			assertThat(d.localHour()).isNull();
			assertThat(d.lowerKwh()).isNull(); // no daily band
			assertThat(d.upperKwh()).isNull();
		});
	}

	@Test
	void aDayWithAMissingHourIsIncompleteAndADayWithoutReadingsHasNoActual() {
		Map<Instant, HourlyConsumption> actual = new HashMap<>();
		for (Point h : ConsumptionSeries.hourly(SAT, SAT, 1, Map.of(), Map.of(), List.of(), CALENDAR)) {
			if (h.localHour() != 5) {
				actual.put(h.start(), new HourlyConsumption(BigDecimal.ONE, 2, 0));
			}
		}

		List<Point> days = ConsumptionSeries.daily(ConsumptionSeries.hourly(SAT, SUN, 1, actual, Map.of(), List.of(), CALENDAR));

		assertThat(days.get(0).actualKwh()).isEqualByComparingTo("23");
		assertThat(days.get(0).complete()).isFalse();
		assertThat(days.get(1).actualKwh()).isNull();
		assertThat(days.get(1).complete()).isFalse();
	}

	@Test
	void granularityAcceptsEitherCase() {
		assertThat(Granularity.parse("hour")).isEqualTo(Granularity.HOUR);
		assertThat(Granularity.parse("DAY")).isEqualTo(Granularity.DAY);
		assertThatIllegalArgumentException().isThrownBy(() -> Granularity.parse("week"));
	}

	private static Expected expected(String kwh, boolean lowConfidence) {
		BigDecimal e = new BigDecimal(kwh);
		return new Expected(e, e.subtract(BigDecimal.ONE), e.add(BigDecimal.ONE), lowConfidence);
	}
}
