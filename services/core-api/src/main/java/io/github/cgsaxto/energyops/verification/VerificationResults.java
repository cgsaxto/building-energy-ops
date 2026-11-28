package io.github.cgsaxto.energyops.verification;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Published query API: a case's verifications, newest first, for the case detail (CASE-08, VER-05). */
public interface VerificationResults {

	List<Summary> forCase(UUID caseId);

	/** Each of these cases' latest COMPLETED verification, by case id; cases without one are absent. */
	Map<UUID, Summary> latestCompleted(Collection<UUID> caseIds);

	/**
	 * {@code avoidedCiLowKwh}/{@code avoidedCiHighKwh} are the calibrated 90 % interval, the raw bootstrap one scaled
	 * by {@code ciScale} (docs/analytics.md §4.3). Null fields: not run yet, or not applicable (e.g. money without a tariff, or any savings figure when
	 * {@code savingsReason} says why they are NOT_ESTIMABLE). {@code days} is filled by {@link #forCase} only, and
	 * is empty for meter (data-quality) verifications and ones completed before days were kept.
	 */
	record Summary(UUID id, String status, LocalDate reportingFrom, LocalDate reportingTo, int extensions,
			Instant completedAt, String recoveryOutcome, String savingsStatus, String savingsReason, Integer faultDaysUsed,
			BigDecimal faultExcessKwhPerDay, BigDecimal reportingExcessKwhPerDay, BigDecimal reportingCiLowKwh,
			BigDecimal reportingCiHighKwh, BigDecimal bandShare, Boolean weatherAdjusted, BigDecimal avoidedKwh,
			BigDecimal avoidedCiLowKwh, BigDecimal avoidedCiHighKwh, BigDecimal avoidedEur, BigDecimal avoidedKgCo2,
			BigDecimal annualKwh, BigDecimal annualEur, BigDecimal annualKgCo2, BigDecimal estimatedReadShare,
			BigDecimal cvRmse, BigDecimal nmbe, Boolean lowConfidence, BigDecimal naiveBeforeKwh,
			BigDecimal naiveAfterKwh, String failureReason, BigDecimal avoidedBootstrapCiLowKwh,
			BigDecimal avoidedBootstrapCiHighKwh, BigDecimal ciScale, String deferralReason, List<Day> days) {
	}

	/**
	 * A day the verification judged, with the normal baseline it used (UI-03's before/after chart).
	 *
	 * @param period     FAULT or REPORTING
	 * @param avoidedKwh reporting days with a savings estimate only
	 */
	record Day(LocalDate date, String period, boolean complete, BigDecimal actualKwh, BigDecimal expectedKwh,
			BigDecimal excessKwh, BigDecimal avoidedKwh) {
	}
}
