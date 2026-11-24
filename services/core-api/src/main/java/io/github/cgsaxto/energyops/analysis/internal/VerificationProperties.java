package io.github.cgsaxto.energyops.analysis.internal;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Verification parameters sent in every verification manifest; defaults are docs/analytics.md §4.
 *
 * @param absThresholdKwh the RECOVERED limit's floor, max(0.1 × F, this): 10 kWh since Phase 6c (15 kept small
 *                        faults with a third still there "recovered"); detection's floor stays 15
 * @param ciScale         split-conformal scale of the ESTIMATED interval's bootstrap half-widths, fitted in Phase 6c
 *                        on the benchmark's development split so that 90 % of independent cases' true savings fall
 *                        inside (evaluation/benchmark)
 */
@Validated
@ConfigurationProperties("energyops.analysis.verification")
record VerificationProperties(
		@DefaultValue("4") @Min(1) int minTrainingWeeks,
		@DefaultValue("0.9") @DecimalMin("0") @DecimalMax("1") BigDecimal minCompleteShare,
		@DefaultValue("10") @DecimalMin("0") BigDecimal absThresholdKwh,
		@DefaultValue("0.8") @DecimalMin("0") @DecimalMax("1") BigDecimal recoveredBandShare,
		@DefaultValue("0.1") @DecimalMin("0") BigDecimal recoveredRelExcess,
		@DefaultValue("0.5") @DecimalMin("0") BigDecimal partialRelExcess,
		@DefaultValue("4") @Min(1) int minReportingDays,
		@DefaultValue("4") @Min(1) int estimatedMinFaultDays,
		@DefaultValue("2") @Min(1) int estimatedMinFaultWeeks,
		@DefaultValue("0.25") @DecimalMin("0") @DecimalMax("1") BigDecimal estimatedMaxEstimatedShare,
		@DefaultValue("8") @Min(1) int temperatureTermMinFaultDays,
		@DefaultValue("1000") @Min(100) int bootstrapIterations,
		@DefaultValue("14") @Min(1) int naiveWindowDays,
		@DefaultValue("2.099") @DecimalMin(value = "0", inclusive = false) BigDecimal ciScale) {
}
