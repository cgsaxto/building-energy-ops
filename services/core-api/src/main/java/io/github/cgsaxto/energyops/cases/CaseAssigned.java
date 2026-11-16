package io.github.cgsaxto.energyops.cases;

import java.time.Instant;
import java.util.UUID;

/**
 * A case was assigned or reassigned by a person (auto-assignment at opening is part of {@link CaseOpened}).
 *
 * @param previous the former assignee's subject, null if the case was OPEN
 * @param at       when it was assigned; with the case, identifies this assignment
 */
public record CaseAssigned(UUID caseId, String reference, UUID buildingId, String assignee, String previous,
		String severity, Instant at) {
}
