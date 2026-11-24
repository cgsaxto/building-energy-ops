package io.github.cgsaxto.energyops.analysis;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A verification job's result was applied (contracts/analysis/verification-result.schema.json). Energy only; the
 * verification module prices it. Field meanings: docs/analytics.md §4.
 */
public record VerificationAnalysed(UUID jobId, String resultKey, String modelVersion, long seed, Model model,
		String recoveryOutcome, Fault fault, Reporting reporting, Savings savings, Naive naive, List<Day> days) {

	public VerificationAnalysed {
		days = List.copyOf(days);
	}

	/** @param status FITTED or INSUFFICIENT_TRAINING_DATA */
	public record Model(String status, BigDecimal cvRmse, BigDecimal nmbe, boolean passesAshraeG14,
			boolean lowConfidence) {
	}

	public record Fault(int affectedDays, int completeDays, BigDecimal meanExcessKwh) {
	}

	/** @param faultReferenceKwh what the fault would add per reporting day; weather-adjusted when so flagged */
	public record Reporting(int affectedDays, int completeDays, BigDecimal completeShare, BigDecimal meanExcessKwh,
			BigDecimal ciLowKwh, BigDecimal ciHighKwh, BigDecimal bandShare, BigDecimal faultReferenceKwh,
			boolean weatherAdjusted, BigDecimal estimatedReadShare) {
	}

	/**
	 * @param ciLowKwh           the calibrated 90 % interval (ESTIMATED only)
	 * @param bootstrapCiLowKwh  the raw day-block bootstrap interval it was scaled from
	 * @param ciScale            the split-conformal scale applied
	 * @param status ESTIMATED, INDICATIVE or NOT_ESTIMABLE
	 * @param reason why NOT_ESTIMABLE (NO_VALID_BASELINE, NO_FAULT_DAYS, INSUFFICIENT_DATA, FAULT_NOT_RECOVERED);
	 *               null otherwise
	 */
	public record Savings(String status, String reason, int faultDaysUsed, int faultWeeks, boolean temperatureTerm,
			BigDecimal avoidedKwh, BigDecimal ciLowKwh, BigDecimal ciHighKwh, BigDecimal avoidedKwhPerAffectedDay,
			BigDecimal bootstrapCiLowKwh, BigDecimal bootstrapCiHighKwh, BigDecimal ciScale) {
	}

	public record Naive(BigDecimal beforeMeanKwh, BigDecimal afterMeanKwh, int beforeDays, int afterDays) {
	}

	/** @param period FAULT or REPORTING */
	public record Day(LocalDate date, String period, boolean complete, BigDecimal actualKwh, BigDecimal expectedKwh,
			BigDecimal excessKwh, BigDecimal avoidedKwh) {
	}
}
