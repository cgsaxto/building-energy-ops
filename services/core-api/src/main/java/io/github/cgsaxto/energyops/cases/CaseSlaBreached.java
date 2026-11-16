package io.github.cgsaxto.energyops.cases;

import java.time.LocalDate;
import java.util.UUID;

/**
 * An SLA's due date has passed without the action (docs/case-lifecycle.md). Once per case, SLA and due date.
 *
 * @param sla      ACKNOWLEDGE or RESOLVE
 * @param assignee staff subject; null for an OPEN case nobody was assigned to yet
 */
public record CaseSlaBreached(UUID caseId, String reference, UUID buildingId, String severity, String sla,
		LocalDate dueOn, String assignee) {
}
