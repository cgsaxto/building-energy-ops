package io.github.cgsaxto.energyops.verification;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Published API: the cases module hands over a resolved case to be verified (VER-01). Called in the resolving
 * transaction, so a resolved case always has its verification. The result comes back as
 * {@code VerificationCompleted}; cases depends on verification, never the other way round.
 */
public interface VerificationScheduler {

	void schedule(ResolvedCase resolved);

	/**
	 * @param meterId          data-quality cases only
	 * @param type             the case type, e.g. NON_WORKING_DAY_HIGH_USAGE
	 * @param firstAffectedDay first day of the earliest occurrence: the anomaly started then
	 * @param assignee         staff subject of who resolved it, told the result
	 */
	record ResolvedCase(UUID caseId, String reference, UUID buildingId, UUID meterId, String type,
			LocalDate firstAffectedDay, Instant resolvedAt, String assignee) {
	}
}
