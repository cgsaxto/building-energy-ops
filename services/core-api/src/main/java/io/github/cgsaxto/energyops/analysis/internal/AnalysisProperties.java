package io.github.cgsaxto.energyops.analysis.internal;

import java.math.BigDecimal;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Detection parameters sent to the analytics service in every manifest (docs/analytics.md §3). The thresholds were
 * tuned on the Phase 6 benchmark's development split only (6b-2), together with analytics' TOWT variant that gives
 * non-working days their own temperature terms: the two belong together. With the shared terms, the same thresholds
 * raised 75 false cases instead of 1. {@code relThreshold} 0.1 is the floor of that tuning; {@code minHoursAbove}
 * 0 switches the hours-above-the-band check off, because one band σ for all hours is too wide on quiet weekends.
 *
 * @param trainingWeeks length of the rolling training window before the evaluated days
 * @param maxTrainingWeeks how far the window may be extended back to find enough usable non-working days
 * @param minNonWorkingTrainingDays usable (not excluded) non-working days the training window must hold
 * @param creepWeeks             AFTER_HOURS_BASELOAD_CREEP: weeks of night-time levels (Phase 6e-1, development split)
 * @param creepMinRise           the levels' Theil-Sen rise, as a share of the first week's, above which a case opens
 * @param creepMaxStepShare      no case when one week-to-week jump is more than this share of the rise: a step (lights
 *                               left on, which the weekend detector reports), not a creep
 */
@Validated
@ConfigurationProperties("energyops.analysis.detection")
record AnalysisProperties(
		@DefaultValue("0.1") @DecimalMin(value = "0", inclusive = false) BigDecimal relThreshold,
		@DefaultValue("15") @DecimalMin("0") BigDecimal absThresholdKwh,
		@DefaultValue("0") @Min(0) int minHoursAbove,
		@DefaultValue("2") @Min(1) int minConsecutiveDays,
		@DefaultValue("0.9") @DecimalMin("0") @DecimalMax("1") BigDecimal minCompleteShare,
		@DefaultValue("4") @Min(1) int minTrainingWeeks,
		@DefaultValue("8") @Min(1) int trainingWeeks,
		@DefaultValue("16") @Min(1) int maxTrainingWeeks,
		@DefaultValue("4") @Min(0) int minNonWorkingTrainingDays,
		@DefaultValue("8") @Min(3) int creepWeeks,
		@DefaultValue("0.075") @DecimalMin(value = "0", inclusive = false) BigDecimal creepMinRise,
		@DefaultValue("0.5") @DecimalMin(value = "0", inclusive = false) @DecimalMax("1") BigDecimal creepMaxStepShare) {
}
