package io.github.cgsaxto.energyops.cases.internal;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMin;

import io.github.cgsaxto.energyops.cases.domain.Severity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Case-opening rules (docs/case-lifecycle.md, "Opening cases").
 *
 * @param mediumFromEurPerWeek  CASE-04 threshold
 * @param highFromEurPerWeek    CASE-04 threshold
 * @param fallbackRateEurPerKwh prices the excess when a building has no tariff for the day
 * @param dataQualitySeverity   data-quality findings have no cost; their cases get this severity
 */
@Validated
@ConfigurationProperties("energyops.cases")
record CasesProperties(
		@DefaultValue("20") @DecimalMin("0") BigDecimal mediumFromEurPerWeek,
		@DefaultValue("75") @DecimalMin("0") BigDecimal highFromEurPerWeek,
		@DefaultValue("0.25") @DecimalMin("0") BigDecimal fallbackRateEurPerKwh,
		@DefaultValue("MEDIUM") Severity dataQualitySeverity) {

	Severity.Thresholds thresholds() {
		return new Severity.Thresholds(mediumFromEurPerWeek, highFromEurPerWeek);
	}
}
