package io.github.cgsaxto.energyops.shared.calendar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.Month;
import java.time.temporal.TemporalAdjusters;
import java.util.Set;
import java.util.TreeSet;

/**
 * Statutory Irish public holidays, computed for any year (ADR-0010).
 *
 * <p>Only the statutory dates are returned. When a holiday falls on a weekend, Irish law gives
 * employees an entitlement (a day off, extra pay, …) but no automatic substitute public holiday, so no
 * "observed" weekday is added here. Organisations that close on a substitute Monday configure it as an
 * organisation non-working day. One-off holidays (such as 18 March 2022) are handled the same way.
 */
public final class IrishPublicHolidays {

	/** St Brigid's Day became a public holiday in 2023. */
	static final int ST_BRIGIDS_DAY_FIRST_YEAR = 2023;

	private IrishPublicHolidays() {
	}

	public static Set<LocalDate> forYear(int year) {
		Set<LocalDate> holidays = new TreeSet<>();
		holidays.add(LocalDate.of(year, Month.JANUARY, 1));
		if (year >= ST_BRIGIDS_DAY_FIRST_YEAR) {
			holidays.add(stBrigidsDay(year));
		}
		holidays.add(LocalDate.of(year, Month.MARCH, 17));
		holidays.add(easterSunday(year).plusDays(1));
		holidays.add(firstMonday(year, Month.MAY));
		holidays.add(firstMonday(year, Month.JUNE));
		holidays.add(firstMonday(year, Month.AUGUST));
		holidays.add(LocalDate.of(year, Month.OCTOBER, 1).with(TemporalAdjusters.lastInMonth(DayOfWeek.MONDAY)));
		holidays.add(LocalDate.of(year, Month.DECEMBER, 25));
		holidays.add(LocalDate.of(year, Month.DECEMBER, 26));
		return Set.copyOf(holidays);
	}

	public static boolean isPublicHoliday(LocalDate date) {
		return forYear(date.getYear()).contains(date);
	}

	/** First Monday in February, or 1 February if that day is a Friday. */
	static LocalDate stBrigidsDay(int year) {
		LocalDate first = LocalDate.of(year, Month.FEBRUARY, 1);
		return first.getDayOfWeek() == DayOfWeek.FRIDAY ? first : firstMonday(year, Month.FEBRUARY);
	}

	/** Easter Sunday in the Gregorian calendar (anonymous Gregorian algorithm, "Meeus/Jones/Butcher"). */
	static LocalDate easterSunday(int year) {
		int a = year % 19;
		int b = year / 100;
		int c = year % 100;
		int d = b / 4;
		int e = b % 4;
		int f = (b + 8) / 25;
		int g = (b - f + 1) / 3;
		int h = (19 * a + b - d - g + 15) % 30;
		int i = c / 4;
		int k = c % 4;
		int l = (32 + 2 * e + 2 * i - h - k) % 7;
		int m = (a + 11 * h + 22 * l) / 451;
		int month = (h + l - 7 * m + 114) / 31;
		int day = ((h + l - 7 * m + 114) % 31) + 1;
		return LocalDate.of(year, month, day);
	}

	private static LocalDate firstMonday(int year, Month month) {
		return LocalDate.of(year, month, 1).with(TemporalAdjusters.firstInMonth(DayOfWeek.MONDAY));
	}
}
