package io.github.cgsaxto.energyops.analysis;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Published command API: run a verification analysis (docs/analytics.md §4) through the job pipeline. The result
 * comes back as {@link VerificationAnalysed}, or the job fails with {@link AnalysisJobFailed}.
 */
public interface VerificationJobs {

	/** @return the job id */
	UUID request(Spec spec);

	/**
	 * @param caseType      decides the affected days, e.g. NON_WORKING_DAY_HIGH_USAGE
	 * @param trainingFrom  normal baseline: up to 8 weeks before the anomaly started
	 * @param faultFrom     the first occurrence's first day
	 * @param reportingFrom the day after resolution
	 * @param seed          for the bootstrap, so the result can be reproduced
	 */
	record Spec(UUID buildingId, String caseReference, String caseType, LocalDate trainingFrom, LocalDate trainingTo,
			LocalDate faultFrom, Instant resolvedAt, LocalDate reportingFrom, LocalDate reportingTo, long seed) {
	}
}
