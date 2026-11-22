package io.github.cgsaxto.energyops.analysis.internal;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import io.github.cgsaxto.energyops.analysis.internal.DetectionWindows.Window;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DetectionWindowsTests {

	private static final OrganisationCalendar IRISH = OrganisationCalendar.irish();

	private static List<Window> plan(LocalDate... days) {
		return DetectionWindows.plan(Set.of(days), day -> !IRISH.isWorkingDay(day));
	}

	private static Window window(String from, String to) {
		return new Window(LocalDate.parse(from), LocalDate.parse(to));
	}

	@Test
	void sundaysFileReevaluatesSaturdayToo() {
		assertThat(plan(LocalDate.of(2026, 10, 4))).containsExactly(window("2026-10-03", "2026-10-04"));
	}

	@Test
	void saturdaysFileEvaluatesSaturdayAlone() {
		assertThat(plan(LocalDate.of(2026, 10, 3))).containsExactly(window("2026-10-03", "2026-10-03"));
	}

	@Test
	void workingDaysNeedNoDetectionJob() {
		assertThat(plan(LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 6))).isEmpty();
	}

	@Test
	void bankHolidayMondayJoinsTheWeekend() {
		// Mon 26 Oct 2026 is the October bank holiday.
		assertThat(plan(LocalDate.of(2026, 10, 26))).containsExactly(window("2026-10-24", "2026-10-26"));
	}

	@Test
	void aLongRangeGivesOneWindowPerWeekend() {
		List<LocalDate> days = LocalDate.of(2026, 9, 28).datesUntil(LocalDate.of(2026, 10, 19)).toList();

		assertThat(DetectionWindows.plan(days, day -> !IRISH.isWorkingDay(day))).containsExactly(
				window("2026-10-03", "2026-10-04"), window("2026-10-10", "2026-10-11"), window("2026-10-17", "2026-10-18"));
	}

	@Test
	void trainingIsTheWeeksBeforeTheWindow() {
		assertThat(window("2026-10-03", "2026-10-04").trainingWindow(8)).isEqualTo(window("2026-08-08", "2026-10-02"));
	}

	// --- Training window ----------------------------------------------------------------------------------

	private static Window training(Set<LocalDate> excluded) {
		Window evaluation = window("2026-10-03", "2026-10-04");
		return DetectionWindows.training(evaluation, 8, 16, 4,
				day -> !IRISH.isWorkingDay(day) && !excluded.contains(day));
	}

	private static Set<LocalDate> weekendsBetween(String from, String to) {
		return LocalDate.parse(from).datesUntil(LocalDate.parse(to).plusDays(1))
			.filter(d -> d.getDayOfWeek().getValue() >= 6)
			.collect(java.util.stream.Collectors.toSet());
	}

	@Test
	void theTrainingWindowIsEightWeeksWhileItHoldsEnoughUsableNonWorkingDays() {
		assertThat(training(Set.of())).isEqualTo(window("2026-08-08", "2026-10-02"));
		// Six of its eight weekends excluded: two weekends (4 days) are still usable.
		assertThat(training(weekendsBetween("2026-08-22", "2026-10-02"))).isEqualTo(window("2026-08-08", "2026-10-02"));
	}

	@Test
	void afterAFaultOverManyWeekendsTheWindowReachesBackForUsableNonWorkingDays() {
		// Every weekend of the 8 weeks was a candidate: two weeks earlier hold two usable weekends.
		assertThat(training(weekendsBetween("2026-08-08", "2026-10-02"))).isEqualTo(window("2026-07-25", "2026-10-02"));
	}

	@Test
	void theWindowStopsAtTheMaximumEvenIfNothingIsUsable() {
		assertThat(training(weekendsBetween("2026-01-01", "2026-10-02"))).isEqualTo(window("2026-06-13", "2026-10-02"));
	}
}
