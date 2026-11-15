package io.github.cgsaxto.energyops.cases;

import java.time.LocalDate;
import java.util.UUID;

/**
 * A new case (CASE-01). Notifications (Phase 4d) email the assignee, grouped per building and import.
 *
 * @param meterId  set for DATA_QUALITY cases
 * @param assignee staff subject, or null if the case waits OPEN for the energy manager to assign
 * @param batchId  the import that led to the detection, when known
 */
public record CaseOpened(UUID caseId, String reference, UUID buildingId, UUID meterId, String type, String severity,
		String assignee, LocalDate acknowledgeBy, LocalDate resolveBy, UUID batchId) {
}
