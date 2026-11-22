package io.github.cgsaxto.energyops.verification;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A verification finished (VER-02, VER-03). Cases act on the recovery outcome only (VER-04); the savings figures
 * are for reporting. Energy figures are kWh, priced with the tariff valid on each day; money and CO2 are null
 * without a tariff or when savings are NOT_ESTIMABLE.
 *
 * @param savingsReason why savings are NOT_ESTIMABLE (docs/analytics.md §4.3), or NOT_APPLICABLE for a data-quality
 *                      case; null otherwise
 * @param extension     the reporting period was extended after INSUFFICIENT_DATA and is verified again
 * @param annualKwh     avoided kWh per affected day × affected days in a year of the organisation calendar
 * @param assignee      staff subject of the case's assignee when it was resolved
 * @param previousOutcome the outcome of the verification this one re-ran after revised readings (VER-06); null
 *                        for a first run
 */
public record VerificationCompleted(UUID verificationId, UUID caseId, String caseReference, UUID buildingId,
		String assignee,
		LocalDate reportingFrom, LocalDate reportingTo, String recoveryOutcome, String savingsStatus,
		String savingsReason, int faultDaysUsed, BigDecimal avoidedKwh, BigDecimal avoidedCiLowKwh, BigDecimal avoidedCiHighKwh,
		BigDecimal avoidedEur, BigDecimal annualKwh, BigDecimal annualEur, BigDecimal annualKgCo2,
		boolean lowConfidence, boolean extension, String previousOutcome) {

	public boolean rerun() {
		return previousOutcome != null;
	}
}
