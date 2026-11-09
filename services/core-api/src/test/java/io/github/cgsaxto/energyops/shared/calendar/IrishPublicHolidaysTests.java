package io.github.cgsaxto.energyops.shared.calendar;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class IrishPublicHolidaysTests {

	@Test
	void all2026HolidaysAreComputed() {
		assertThat(IrishPublicHolidays.forYear(2026)).containsExactlyInAnyOrder(
				LocalDate.of(2026, 1, 1),   // New Year's Day
				LocalDate.of(2026, 2, 2),   // St Brigid's Day: 1 Feb is a Sunday -> first Monday
				LocalDate.of(2026, 3, 17),  // St Patrick's Day
				LocalDate.of(2026, 4, 6),   // Easter Monday
				LocalDate.of(2026, 5, 4),   // May bank holiday
				LocalDate.of(2026, 6, 1),   // June bank holiday
				LocalDate.of(2026, 8, 3),   // August bank holiday
				LocalDate.of(2026, 10, 26), // October bank holiday (last Monday)
				LocalDate.of(2026, 12, 25), // Christmas Day
				LocalDate.of(2026, 12, 26)); // St Stephen's Day (a Saturday: no substitute added)
	}

	@ParameterizedTest(name = "St Brigid''s Day {0} -> {1}")
	@CsvSource({
			"2023, 2023-02-06", // 1 Feb Wednesday -> first Monday
			"2024, 2024-02-05", // 1 Feb Thursday -> first Monday
			"2027, 2027-02-01", // 1 Feb is itself a Monday
			"2030, 2030-02-01", // 1 Feb is a Friday -> 1 Feb
	})
	void stBrigidsDayRule(int year, LocalDate expected) {
		assertThat(IrishPublicHolidays.stBrigidsDay(year)).isEqualTo(expected);
		assertThat(IrishPublicHolidays.forYear(year)).contains(expected);
	}

	@Test
	void stBrigidsDayDidNotExistBefore2023() {
		assertThat(IrishPublicHolidays.forYear(2022)).hasSize(9)
			.noneMatch(date -> date.getMonthValue() == 2);
	}

	@ParameterizedTest(name = "Easter {0} -> {1}")
	@CsvSource({
			"2024, 2024-03-31",
			"2025, 2025-04-20",
			"2026, 2026-04-05",
			"2027, 2027-03-28",
			"2038, 2038-04-25", // latest possible date
			"2285, 2285-03-22", // earliest possible date
	})
	void easterSunday(int year, LocalDate expected) {
		assertThat(IrishPublicHolidays.easterSunday(year)).isEqualTo(expected);
	}
}
