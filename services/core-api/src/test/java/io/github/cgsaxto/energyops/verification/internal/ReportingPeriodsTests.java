package io.github.cgsaxto.energyops.verification.internal;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.verification.internal.ReportingPeriods.Period;

import static org.assertj.core.api.Assertions.assertThat;

class ReportingPeriodsTests {

	static final OrganisationCalendar IRISH = OrganisationCalendar.irish();

	@Test
	void corkFixedOnThursday8OctReportsFortnightFromFriday() {
		Period reporting = ReportingPeriods.reporting(LocalDate.of(2026, 10, 8), d -> !IRISH.isWorkingDay(d));

		assertThat(reporting).isEqualTo(new Period(LocalDate.of(2026, 10, 9), LocalDate.of(2026, 10, 22)));
		assertThat(reporting.affectedDays(d -> !IRISH.isWorkingDay(d))).isEqualTo(4); // 10-11 and 17-18 Oct
	}

	@Test
	void theBaselineIsTheEightWeeksBeforeTheAnomaly() {
		assertThat(ReportingPeriods.baseline(LocalDate.of(2026, 10, 3)))
			.isEqualTo(new Period(LocalDate.of(2026, 8, 8), LocalDate.of(2026, 10, 2)));
	}

	@Test
	void aPeriodWithTooFewAffectedDaysIsLengthenedUntilItHasFour() {
		// A type affecting Sundays only: 14 days hold 2, so the period runs to the fourth Sunday.
		Period reporting = ReportingPeriods.reporting(LocalDate.of(2026, 10, 8),
				d -> d.getDayOfWeek() == DayOfWeek.SUNDAY);

		assertThat(reporting.to()).isEqualTo(LocalDate.of(2026, 11, 1));
	}

	@Test
	void organisationShutdownDaysCountAsAffectedDays() {
		// Fixed on Tue 22 Dec 2026 before a shutdown 24-31 Dec: the fortnight holds far more than four.
		OrganisationCalendar christmas = OrganisationCalendar.irishWith(List.of(LocalDate.of(2026, 12, 24),
				LocalDate.of(2026, 12, 29), LocalDate.of(2026, 12, 30), LocalDate.of(2026, 12, 31)));
		Period reporting = ReportingPeriods.reporting(LocalDate.of(2026, 12, 22), d -> !christmas.isWorkingDay(d));

		// 23 Dec - 5 Jan: the shutdown (24, 29-31 Dec), public holidays (25-26 Dec, 1 Jan) and weekends. St Stephen's
		// Day is a Saturday; Monday 28 Dec only counts if the organisation adds it (ADR-0010: no automatic substitute).
		assertThat(reporting.affectedDays(d -> !christmas.isWorkingDay(d))).isEqualTo(10);
		assertThat(reporting.affectedDays(d -> !IRISH.isWorkingDay(d))).isEqualTo(6); // without the shutdown
	}

	@Test
	void anExtensionAddsAWeek() {
		Period reporting = new Period(LocalDate.of(2026, 10, 9), LocalDate.of(2026, 10, 22));

		assertThat(ReportingPeriods.extended(reporting)).isEqualTo(new Period(LocalDate.of(2026, 10, 9),
				LocalDate.of(2026, 10, 29)));
	}

	@Test
	void theLengtheningStopsAtSixtyDays() {
		Period reporting = ReportingPeriods.reporting(LocalDate.of(2026, 10, 8), d -> false);

		assertThat(reporting.to()).isEqualTo(LocalDate.of(2026, 10, 9).plusDays(59));
	}
}
