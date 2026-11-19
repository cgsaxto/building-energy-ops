package io.github.cgsaxto.energyops.verification.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.analysis.VerificationAnalysed.Day;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.Tariff;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.verification.internal.SavingsPricing.Priced;

import static org.assertj.core.api.Assertions.assertThat;

class SavingsPricingTests {

	static final OrganisationCalendar IRISH = OrganisationCalendar.irish();

	static final LocalDate REPORTING_END = LocalDate.of(2026, 10, 22);

	static final Tariff DEMO = tariff("0.25", "0.25");

	/** Cork's four reporting days, 170 kWh avoided on each, as in docs/demo-scenario.md. */
	static final List<Day> CORK = List.of(day("2026-10-10", "170"), day("2026-10-11", "170"), day("2026-10-17", "170"),
			day("2026-10-18", "170"), new Day(LocalDate.of(2026, 10, 3), "FAULT", true, null, null, null, null));

	@Test
	void theDemoFiguresFollowFromOneTariffAndTheCalendar() {
		Priced priced = SavingsPricing.price(CORK, new BigDecimal("170"), REPORTING_END, d -> Optional.of(DEMO),
				d -> !IRISH.isWorkingDay(d));

		assertThat(priced.avoidedEur()).isEqualByComparingTo("170.00"); // 680 kWh at EUR 0.25
		assertThat(priced.avoidedKgCo2()).isEqualByComparingTo("170.00");
		// 23 Oct 2026 - 22 Oct 2027: 104 weekend days and 9 weekday public holidays.
		assertThat(priced.affectedDaysPerYear()).isEqualTo(113);
		assertThat(priced.annualKwh()).isEqualByComparingTo("19210.0"); // docs: "≈ 19,200 kWh"
		assertThat(priced.annualEur()).isEqualByComparingTo("4802.50"); // "≈ EUR 4,800"
		assertThat(priced.annualKgCo2()).isEqualByComparingTo("4802.5"); // "≈ 4.8 t CO2"
	}

	@Test
	void eachDayIsPricedWithTheTariffValidThatDay() {
		LocalDate change = LocalDate.of(2026, 10, 15);
		Tariff dearer = tariff("0.30", "0.20");

		Priced priced = SavingsPricing.price(CORK, new BigDecimal("170"), REPORTING_END,
				d -> Optional.of(d.isBefore(change) ? DEMO : dearer), d -> !IRISH.isWorkingDay(d));

		assertThat(priced.avoidedEur()).isEqualByComparingTo("187.00"); // 340 x 0.25 + 340 x 0.30
		assertThat(priced.avoidedKgCo2()).isEqualByComparingTo("153.00"); // 340 x 0.25 + 340 x 0.20
		assertThat(priced.annualEur()).isEqualByComparingTo("5763.00"); // the tariff valid at the end: 19210 x 0.30
	}

	@Test
	void withoutATariffNoMoneyOrCarbonIsClaimed() {
		Priced priced = SavingsPricing.price(CORK, new BigDecimal("170"), REPORTING_END,
				d -> d.isBefore(LocalDate.of(2026, 10, 17)) ? Optional.of(DEMO) : Optional.empty(),
				d -> !IRISH.isWorkingDay(d));

		assertThat(priced.avoidedEur()).isNull();
		assertThat(priced.avoidedKgCo2()).isNull();
		assertThat(priced.annualKwh()).isEqualByComparingTo("19210.0"); // energy still stands
		assertThat(priced.annualEur()).isNull();
	}

	@Test
	void nothingIsPricedWhenSavingsAreNotEstimable() {
		assertThat(SavingsPricing.price(CORK, null, REPORTING_END, d -> Optional.of(DEMO), d -> true))
			.isEqualTo(Priced.NONE);
	}

	@Test
	void organisationShutdownDaysRaiseTheAnnualFigure() {
		OrganisationCalendar christmas = OrganisationCalendar.irishWith(List.of(LocalDate.of(2026, 12, 29),
				LocalDate.of(2026, 12, 30), LocalDate.of(2026, 12, 31)));

		Priced priced = SavingsPricing.price(CORK, new BigDecimal("170"), REPORTING_END, d -> Optional.of(DEMO),
				d -> !christmas.isWorkingDay(d));

		assertThat(priced.affectedDaysPerYear()).isEqualTo(116);
	}

	private static Day day(String date, String avoided) {
		return new Day(LocalDate.parse(date), "REPORTING", true, null, null, null, new BigDecimal(avoided));
	}

	private static Tariff tariff(String dayRate, String factor) {
		return new Tariff(new BigDecimal(dayRate), new BigDecimal("0.15"), new BigDecimal(factor));
	}
}
