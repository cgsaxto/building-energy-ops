package io.github.cgsaxto.energyops.shared.calendar;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.stream.Stream;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrganisationCalendarTests {

	private static final Set<LocalDate> CHRISTMAS_SHUTDOWN = Stream
		.iterate(LocalDate.of(2026, 12, 24), d -> !d.isAfter(LocalDate.of(2027, 1, 1)), d -> d.plusDays(1))
		.collect(java.util.stream.Collectors.toUnmodifiableSet());

	private final OrganisationCalendar irish = OrganisationCalendar.irish();

	private final OrganisationCalendar brightwater = OrganisationCalendar.irishWith(CHRISTMAS_SHUTDOWN);

	@ParameterizedTest(name = "{0} + {1} working days = {2}")
	@CsvSource({
			"2026-10-05, 1, 2026-10-06",  // demo: High case opened Mon 5 Oct, acknowledge by Tue 6 Oct
			"2026-10-05, 5, 2026-10-12",  // demo: resolve by Mon 12 Oct
			"2026-10-05, 10, 2026-10-19", // Medium resolve deadline
			"2026-10-16, 1, 2026-10-19",  // Fri -> Mon (Galway Saturday event doesn't count)
			"2026-10-23, 1, 2026-10-27",  // skips Mon 26 Oct, October bank holiday
			"2026-10-24, 0, 2026-10-24",  // zero working days: the start date itself
	})
	void addWorkingDaysExamples(LocalDate start, int days, LocalDate expected) {
		assertThat(irish.addWorkingDays(start, days)).isEqualTo(expected);
	}

	@Test
	void christmasShutdownCountsAsNonWorking() {
		// Wed 23 Dec 2026 + 1: 24 Dec - 1 Jan are shutdown days, 2-3 Jan is a weekend.
		assertThat(brightwater.addWorkingDays(LocalDate.of(2026, 12, 23), 1)).isEqualTo(LocalDate.of(2027, 1, 4));
		assertThat(irish.addWorkingDays(LocalDate.of(2026, 12, 23), 1)).isEqualTo(LocalDate.of(2026, 12, 24));
		assertThat(brightwater.dayType(LocalDate.of(2026, 12, 29))).isEqualTo(DayType.NON_WORKING);
	}

	@Test
	void negativeWorkingDaysAreRejected() {
		assertThatThrownBy(() -> irish.addWorkingDays(LocalDate.of(2026, 1, 5), -1))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Property
	void resultIsAlwaysAWorkingDay(@ForAll("dates") LocalDate start, @ForAll @IntRange(min = 1, max = 60) int n) {
		assertThat(brightwater.isWorkingDay(brightwater.addWorkingDays(start, n))).isTrue();
	}

	@Property
	void resultIsMonotonicInN(@ForAll("dates") LocalDate start, @ForAll @IntRange(min = 0, max = 59) int n) {
		assertThat(irish.addWorkingDays(start, n + 1)).isAfter(irish.addWorkingDays(start, n));
	}

	@Property
	void resultIsAtLeastNCalendarDaysLater(@ForAll("dates") LocalDate start, @ForAll @IntRange(min = 0, max = 60) int n) {
		assertThat(ChronoUnit.DAYS.between(start, irish.addWorkingDays(start, n))).isGreaterThanOrEqualTo(n);
	}

	@Property
	void extraNonWorkingDaysNeverMakeADeadlineEarlier(@ForAll("dates") LocalDate start,
			@ForAll @IntRange(min = 0, max = 60) int n) {
		assertThat(brightwater.addWorkingDays(start, n)).isAfterOrEqualTo(irish.addWorkingDays(start, n));
	}

	@Provide
	Arbitrary<LocalDate> dates() {
		return Arbitraries.longs()
			.between(0, ChronoUnit.DAYS.between(LocalDate.of(2023, 1, 1), LocalDate.of(2035, 12, 31)))
			.map(offset -> LocalDate.of(2023, 1, 1).plusDays(offset));
	}
}
