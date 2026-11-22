package io.github.cgsaxto.energyops.analysis.internal;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Detection parameters sent to the analytics service in every manifest (docs/analytics.md §3). Defaults are the
 * documented values; Phase 6 tunes them on the development split only.
 *
 * @param trainingWeeks length of the rolling training window before the evaluated days
 * @param maxTrainingWeeks how far the window may be extended back to find enough usable non-working days
 * @param minNonWorkingTrainingDays usable (not excluded) non-working days the training window must hold
 */
@Validated
@ConfigurationProperties("energyops.analysis.detection")
record AnalysisProperties(
		@DefaultValue("0.5") @DecimalMin(value = "0", inclusive = false) BigDecimal relThreshold,
		@DefaultValue("15") @DecimalMin("0") BigDecimal absThresholdKwh,
		@DefaultValue("4") @Min(0) int minHoursAbove,
		@DefaultValue("2") @Min(1) int minConsecutiveDays,
		@DefaultValue("0.9") @DecimalMin("0") @DecimalMax("1") BigDecimal minCompleteShare,
		@DefaultValue("4") @Min(1) int minTrainingWeeks,
		@DefaultValue("8") @Min(1) int trainingWeeks,
		@DefaultValue("16") @Min(1) int maxTrainingWeeks,
		@DefaultValue("4") @Min(0) int minNonWorkingTrainingDays) {
}
