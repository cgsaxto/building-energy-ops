package io.github.cgsaxto.energyops.reports.internal;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Everything a verification report shows, gathered before rendering so the renderer is a pure function of it:
 * the same model gives the same bytes (and so the same SHA-256).
 */
record ReportModel(CaseFacts caseFacts, Result result, List<Day> days, Instant generatedAt) {

	ReportModel {
		days = List.copyOf(days);
	}

	/** @param resolvedBy display name of who resolved it, if known */
	record CaseFacts(String reference, String type, String severity, String buildingCode, String buildingName,
			LocalDate firstAffectedDay, String rootCause, String rootCauseNote, String actionTaken, Instant resolvedAt,
			String resolvedBy) {
	}

	/** One completed verification (docs/analytics.md §4); money and annual figures null when not estimable. */
	record Result(UUID verificationId, LocalDate baselineFrom, LocalDate baselineTo, LocalDate reportingFrom,
			LocalDate reportingTo, Instant completedAt, String modelVersion, String recoveryOutcome,
			String savingsStatus, String savingsReason, Integer faultDaysUsed, BigDecimal bandShare,
			Boolean weatherAdjusted, BigDecimal cvRmse, BigDecimal nmbe, Boolean lowConfidence, BigDecimal avoidedKwh,
			BigDecimal avoidedCiLowKwh, BigDecimal avoidedCiHighKwh, BigDecimal avoidedEur, BigDecimal avoidedKgCo2,
			Integer affectedDaysPerYear, BigDecimal annualKwh, BigDecimal annualEur, BigDecimal annualKgCo2) {
	}

	/** @param period FAULT or REPORTING */
	record Day(LocalDate date, String period, boolean complete, BigDecimal actualKwh, BigDecimal expectedKwh,
			BigDecimal excessKwh, BigDecimal avoidedKwh) {
	}
}
