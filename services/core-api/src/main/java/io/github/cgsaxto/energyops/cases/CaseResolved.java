package io.github.cgsaxto.energyops.cases;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * The assignee resolved a case: verification schedules a reporting period from it (VER-01, Phase 5).
 *
 * @param firstAffectedDay first day of the earliest occurrence
 * @param lastAffectedDay  last day of the latest occurrence
 */
public record CaseResolved(UUID caseId, String reference, UUID buildingId, UUID meterId, String type,
		String rootCause, Instant resolvedAt, LocalDate firstAffectedDay, LocalDate lastAffectedDay) {
}
