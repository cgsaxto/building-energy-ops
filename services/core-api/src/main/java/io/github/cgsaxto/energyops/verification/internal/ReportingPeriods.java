package io.github.cgsaxto.energyops.verification.internal;

import java.time.LocalDate;
import java.util.function.Predicate;

/**
 * The periods of a verification (VER-01, docs/analytics.md §4.1). Pure.
 *
 * <ul>
 * <li>Normal baseline: the {@value #BASELINE_WEEKS} weeks before the anomaly started.</li>
 * <li>Reporting period: from the day after resolution, {@value #REPORTING_DAYS} days, lengthened until it holds
 * {@value #MIN_AFFECTED_DAYS} affected days of the organisation calendar, at most {@value #MAX_REPORTING_DAYS}
 * days; each extension after INSUFFICIENT_DATA adds {@value #EXTENSION_DAYS} days.</li>
 * </ul>
 */
final class ReportingPeriods {

	static final int BASELINE_WEEKS = 8;

	static final int REPORTING_DAYS = 14;

	static final int MIN_AFFECTED_DAYS = 4;

	static final int MAX_REPORTING_DAYS = 60;

	static final int EXTENSION_DAYS = 7;

	record Period(LocalDate from, LocalDate to) {

		long affectedDays(Predicate<LocalDate> affected) {
			return from.datesUntil(to.plusDays(1)).filter(affected).count();
		}
	}

	private ReportingPeriods() {
	}

	static Period baseline(LocalDate anomalyStart) {
		return new Period(anomalyStart.minusWeeks(BASELINE_WEEKS), anomalyStart.minusDays(1));
	}

	static Period reporting(LocalDate resolvedOn, Predicate<LocalDate> affected) {
		LocalDate from = resolvedOn.plusDays(1);
		LocalDate to = from.plusDays(REPORTING_DAYS - 1);
		while (new Period(from, to).affectedDays(affected) < MIN_AFFECTED_DAYS
				&& to.isBefore(from.plusDays(MAX_REPORTING_DAYS - 1))) {
			to = to.plusDays(1);
		}
		return new Period(from, to);
	}

	/** A data-quality case's meter must then deliver {@value #CLEAN_DAYS} complete, clean days in a row. */
	static final int CLEAN_DAYS = 7;

	static Period meterClean(LocalDate resolvedOn) {
		return new Period(resolvedOn.plusDays(1), resolvedOn.plusDays(CLEAN_DAYS));
	}

	static Period extended(Period reporting) {
		return new Period(reporting.from(), reporting.to().plusDays(EXTENSION_DAYS));
	}
}
