package io.github.cgsaxto.energyops.cases;

import java.time.LocalDate;
import java.util.UUID;

/** A new detection added to an open case for the same subject and type (CASE-01). */
public record CaseOccurrenceAdded(UUID caseId, String reference, UUID buildingId, String severity,
		LocalDate firstDay, LocalDate lastDay, UUID batchId) {
}
