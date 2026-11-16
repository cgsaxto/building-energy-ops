package io.github.cgsaxto.energyops.cases;

import java.time.LocalDate;
import java.util.UUID;

/**
 * An SLA falls due on the next working day or today (docs/case-lifecycle.md). Once per case, SLA and due date.
 *
 * @param sla      ACKNOWLEDGE or RESOLVE
 * @param assignee staff subject; null for an OPEN case nobody was assigned to yet
 */
public record CaseSlaApproaching(UUID caseId, String reference, UUID buildingId, String severity, String sla,
		LocalDate dueOn, String assignee) {
}
