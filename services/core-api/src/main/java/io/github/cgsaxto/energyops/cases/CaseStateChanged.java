package io.github.cgsaxto.energyops.cases;

import java.util.UUID;

/**
 * A case moved between states (or stayed, e.g. an extension) through a lifecycle action.
 *
 * @param action the action, e.g. ACKNOWLEDGE, DISMISS
 * @param actor  the acting user's subject; null for the system
 */
public record CaseStateChanged(UUID caseId, String reference, UUID buildingId, String action, String from, String to,
		String actor) {
}
