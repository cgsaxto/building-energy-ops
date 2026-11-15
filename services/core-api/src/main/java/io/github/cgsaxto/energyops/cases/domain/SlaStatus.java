package io.github.cgsaxto.energyops.cases.domain;

import java.time.LocalDate;

import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;

/**
 * Where a case stands against its SLA on a given day (docs/case-lifecycle.md, working-day SLAs). OPEN and
 * ASSIGNED cases run against the acknowledge date, INVESTIGATING against the resolve date; later states have
 * met the SLA (NONE). DUE_SOON is one working day before the due date, when the SLA job warns.
 */
public enum SlaStatus {
	ON_TRACK, DUE_SOON, DUE_TODAY, BREACHED, NONE;

	public static SlaStatus of(CaseState state, LocalDate acknowledgeBy, LocalDate resolveBy, LocalDate today,
			OrganisationCalendar calendar) {
		LocalDate due = switch (state) {
			case OPEN, ASSIGNED -> acknowledgeBy;
			case INVESTIGATING -> resolveBy;
			default -> null;
		};
		if (due == null) {
			return NONE;
		}
		if (today.isAfter(due)) {
			return BREACHED;
		}
		if (today.isEqual(due)) {
			return DUE_TODAY;
		}
		return calendar.addWorkingDays(today, 1).isEqual(due) ? DUE_SOON : ON_TRACK;
	}
}
