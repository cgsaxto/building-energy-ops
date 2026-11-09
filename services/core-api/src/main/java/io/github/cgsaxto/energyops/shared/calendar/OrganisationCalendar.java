package io.github.cgsaxto.energyops.shared.calendar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Set;

/**
 * The organisation working calendar (ADR-0010): weekends, Irish public holidays and organisation
 * non-working days (e.g. a Christmas shutdown). Used for SLA arithmetic.
 *
 * <p>Building planned activities deliberately play no part here: a Saturday event changes a building's
 * expected consumption, not the days on which staff SLAs are counted.
 */
public final class OrganisationCalendar {

	private final Set<LocalDate> extraNonWorkingDays;

	private OrganisationCalendar(Collection<LocalDate> extraNonWorkingDays) {
		this.extraNonWorkingDays = Set.copyOf(extraNonWorkingDays);
	}

	public static OrganisationCalendar irish() {
		return new OrganisationCalendar(Set.of());
	}

	public static OrganisationCalendar irishWith(Collection<LocalDate> organisationNonWorkingDays) {
		return new OrganisationCalendar(organisationNonWorkingDays);
	}

	public boolean isWorkingDay(LocalDate date) {
		DayOfWeek day = date.getDayOfWeek();
		return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY
				&& !IrishPublicHolidays.isPublicHoliday(date)
				&& !extraNonWorkingDays.contains(date);
	}

	public DayType dayType(LocalDate date) {
		return isWorkingDay(date) ? DayType.WORKING : DayType.NON_WORKING;
	}

	/**
	 * The date {@code workingDays} working days after {@code start}. The start day itself is day 0 and is
	 * never counted, whether or not it is a working day.
	 *
	 * @throws IllegalArgumentException if {@code workingDays} is negative
	 */
	public LocalDate addWorkingDays(LocalDate start, int workingDays) {
		if (workingDays < 0) {
			throw new IllegalArgumentException("workingDays must not be negative: " + workingDays);
		}
		LocalDate date = start;
		int counted = 0;
		while (counted < workingDays) {
			date = date.plusDays(1);
			if (isWorkingDay(date)) {
				counted++;
			}
		}
		return date;
	}
}
