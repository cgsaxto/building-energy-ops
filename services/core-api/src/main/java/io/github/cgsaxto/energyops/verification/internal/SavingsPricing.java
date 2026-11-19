package io.github.cgsaxto.energyops.verification.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

import io.github.cgsaxto.energyops.analysis.VerificationAnalysed.Day;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.Tariff;

/**
 * Prices verified savings (docs/analytics.md §4.3, BLD-03). Pure.
 *
 * <ul>
 * <li>Over the reporting period: each day's avoided kWh at the day rate and emission factor valid on that day, as
 * case severity prices excess. Money and CO2 are null if any priced day has no tariff.</li>
 * <li>Annualised: avoided kWh per affected day × the affected days in the year after the reporting period
 * (organisation calendar), at the tariff valid on the reporting period's last day.</li>
 * </ul>
 */
final class SavingsPricing {

	static final int YEAR_DAYS = 365;

	record Priced(BigDecimal avoidedEur, BigDecimal avoidedKgCo2, Integer affectedDaysPerYear, BigDecimal annualKwh,
			BigDecimal annualEur, BigDecimal annualKgCo2) {

		static final Priced NONE = new Priced(null, null, null, null, null, null);
	}

	private SavingsPricing() {
	}

	static Priced price(List<Day> days, BigDecimal avoidedPerAffectedDay, LocalDate reportingTo,
			Function<LocalDate, Optional<Tariff>> tariffOn, Predicate<LocalDate> affected) {
		if (avoidedPerAffectedDay == null) {
			return Priced.NONE; // NOT_ESTIMABLE
		}
		BigDecimal eur = BigDecimal.ZERO;
		BigDecimal co2 = BigDecimal.ZERO;
		boolean priced = true;
		for (Day day : days) {
			if (!"REPORTING".equals(day.period()) || day.avoidedKwh() == null) {
				continue;
			}
			Optional<Tariff> tariff = tariffOn.apply(day.date());
			if (tariff.isEmpty()) {
				priced = false;
				break;
			}
			eur = eur.add(day.avoidedKwh().multiply(tariff.get().dayRateEurPerKwh()));
			co2 = co2.add(day.avoidedKwh().multiply(tariff.get().emissionFactorKgPerKwh()));
		}
		int perYear = (int) reportingTo.plusDays(1).datesUntil(reportingTo.plusDays(YEAR_DAYS + 1)).filter(affected)
			.count();
		BigDecimal annualKwh = avoidedPerAffectedDay.multiply(BigDecimal.valueOf(perYear)).setScale(1,
				RoundingMode.HALF_UP);
		Optional<Tariff> current = tariffOn.apply(reportingTo);
		return new Priced(priced ? eur.setScale(2, RoundingMode.HALF_UP) : null,
				priced ? co2.setScale(2, RoundingMode.HALF_UP) : null, perYear, annualKwh,
				current.map(t -> annualKwh.multiply(t.dayRateEurPerKwh()).setScale(2, RoundingMode.HALF_UP))
					.orElse(null),
				current.map(t -> annualKwh.multiply(t.emissionFactorKgPerKwh()).setScale(1, RoundingMode.HALF_UP))
					.orElse(null));
	}
}
