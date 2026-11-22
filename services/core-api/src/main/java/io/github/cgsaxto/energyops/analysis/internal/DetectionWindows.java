package io.github.cgsaxto.energyops.analysis.internal;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * Which days a detection job evaluates (docs/analytics.md §3). {@code NON_WORKING_DAY_HIGH_USAGE} looks at runs
 * of consecutive non-working days, so each run of non-working days touched by an import becomes one window,
 * extended backwards over the earlier days of the same run: Sunday's file re-evaluates Saturday too, so the
 * weekend can form a run of two. Working days need no detection job. Pure.
 */
final class DetectionWindows {

	/** A weekend plus adjacent holidays is at most a few days; this bounds the backward extension. */
	static final int MAX_EXTENSION_DAYS = 6;

	record Window(LocalDate from, LocalDate to) {

		Window trainingWindow(int weeks) {
			return new Window(from.minusWeeks(weeks), from.minusDays(1));
		}
	}

	private DetectionWindows() {
	}

	/**
	 * The training window before {@code evaluation} (docs/analytics.md §3): {@code weeks} long, extended a week at a
	 * time, to at most {@code maxWeeks}, until it holds {@code minUsableDays} usable non-working days (non-working and
	 * not excluded). After a fault over many weekends, every non-working day of the plain window is an excluded
	 * candidate day: the detector couldn't judge the next weekend, and that weekend, flagged by nothing, would then
	 * train later models as normal (found on the Phase 6 benchmark).
	 */
	static Window training(Window evaluation, int weeks, int maxWeeks, int minUsableDays,
			Predicate<LocalDate> usableNonWorking) {
		Window window = evaluation.trainingWindow(weeks);
		for (int w = weeks; w < maxWeeks && usable(window, usableNonWorking) < minUsableDays; w++) {
			window = evaluation.trainingWindow(w + 1);
		}
		return window;
	}

	private static long usable(Window window, Predicate<LocalDate> usableNonWorking) {
		return window.from().datesUntil(window.to().plusDays(1)).filter(usableNonWorking).count();
	}

	static List<Window> plan(Collection<LocalDate> affectedDays, Predicate<LocalDate> nonWorking) {
		TreeSet<LocalDate> days = new TreeSet<>();
		for (LocalDate day : affectedDays) {
			if (nonWorking.test(day)) {
				days.add(day);
				LocalDate earlier = day.minusDays(1);
				for (int i = 0; i < MAX_EXTENSION_DAYS && nonWorking.test(earlier); i++, earlier = earlier.minusDays(1)) {
					days.add(earlier);
				}
			}
		}
		List<Window> windows = new ArrayList<>();
		LocalDate start = null;
		LocalDate previous = null;
		for (LocalDate day : days) {
			if (previous == null || !day.equals(previous.plusDays(1))) {
				if (start != null) {
					windows.add(new Window(start, previous));
				}
				start = day;
			}
			previous = day;
		}
		if (start != null) {
			windows.add(new Window(start, previous));
		}
		return List.copyOf(windows);
	}
}
