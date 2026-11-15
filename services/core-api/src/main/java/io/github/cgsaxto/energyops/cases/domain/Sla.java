package io.github.cgsaxto.energyops.cases.domain;

import java.time.LocalDate;

import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;

/**
 * Working-day SLAs (CASE-05, docs/case-lifecycle.md): counted in the organisation calendar from the opening
 * day, which is day 0.
 */
public record Sla(LocalDate acknowledgeBy, LocalDate resolveBy) {

	public static Sla of(Severity severity, LocalDate openedOn, OrganisationCalendar calendar) {
		return new Sla(calendar.addWorkingDays(openedOn, acknowledgeDays(severity)),
				resolveBy(severity, openedOn, calendar));
	}

	/** Also used when a reopened case's resolve SLA restarts. */
	public static LocalDate resolveBy(Severity severity, LocalDate from, OrganisationCalendar calendar) {
		return calendar.addWorkingDays(from, switch (severity) {
			case HIGH -> 5;
			case MEDIUM -> 10;
			case LOW -> 20;
		});
	}

	static int acknowledgeDays(Severity severity) {
		return switch (severity) {
			case HIGH -> 1;
			case MEDIUM -> 2;
			case LOW -> 5;
		};
	}
}
