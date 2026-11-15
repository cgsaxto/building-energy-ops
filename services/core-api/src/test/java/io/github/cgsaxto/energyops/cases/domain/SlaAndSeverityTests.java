package io.github.cgsaxto.energyops.cases.domain;

import java.math.BigDecimal;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;

import static org.assertj.core.api.Assertions.assertThat;

class SlaAndSeverityTests {

	static final OrganisationCalendar CALENDAR = OrganisationCalendar.irish();

	static final LocalDate MON_5_OCT = LocalDate.of(2026, 10, 5);

	@Test
	void documentedExamples() {
		// docs/case-lifecycle.md: a High case opened Mon 5 Oct 2026 ...
		assertThat(Sla.of(Severity.HIGH, MON_5_OCT, CALENDAR))
			.isEqualTo(new Sla(LocalDate.of(2026, 10, 6), LocalDate.of(2026, 10, 12)));
		// ... a Medium case opened the same day.
		assertThat(Sla.of(Severity.MEDIUM, MON_5_OCT, CALENDAR))
			.isEqualTo(new Sla(LocalDate.of(2026, 10, 7), LocalDate.of(2026, 10, 19)));
	}

	@Test
	void theOctoberBankHolidayIsSkipped() {
		// Opened Fri 23 Oct, High: ack Mon 26 Oct is a public holiday, so Tue 27 Oct.
		assertThat(Sla.of(Severity.HIGH, LocalDate.of(2026, 10, 23), CALENDAR).acknowledgeBy())
			.isEqualTo(LocalDate.of(2026, 10, 27));
	}

	@Test
	void aCaseOpenedOnASaturdayCountsFromTheNextWorkingDay() {
		assertThat(Sla.of(Severity.HIGH, LocalDate.of(2026, 10, 3), CALENDAR).acknowledgeBy())
			.isEqualTo(MON_5_OCT);
		assertThat(Sla.of(Severity.LOW, MON_5_OCT, CALENDAR))
			.isEqualTo(new Sla(LocalDate.of(2026, 10, 12), LocalDate.of(2026, 11, 3))); // skips Mon 26 Oct
	}

	@Test
	void severityFromWeeklyCostAtTheBoundaries() {
		Severity.Thresholds t = Severity.Thresholds.DEFAULT;
		assertThat(Severity.fromWeeklyCost(new BigDecimal("19.99"), t)).isEqualTo(Severity.LOW);
		assertThat(Severity.fromWeeklyCost(new BigDecimal("20.00"), t)).isEqualTo(Severity.MEDIUM);
		assertThat(Severity.fromWeeklyCost(new BigDecimal("74.99"), t)).isEqualTo(Severity.MEDIUM);
		assertThat(Severity.fromWeeklyCost(new BigDecimal("75"), t)).isEqualTo(Severity.HIGH);
		// The demo: the Cork weekend's 335 kWh excess at EUR 0.25/kWh.
		assertThat(Severity.fromWeeklyCost(new BigDecimal("335.349").multiply(new BigDecimal("0.25")), t))
			.isEqualTo(Severity.HIGH);
		assertThat(Severity.LOW.max(Severity.HIGH)).isEqualTo(Severity.HIGH);
		assertThat(Severity.HIGH.max(Severity.MEDIUM)).isEqualTo(Severity.HIGH);
	}
}
