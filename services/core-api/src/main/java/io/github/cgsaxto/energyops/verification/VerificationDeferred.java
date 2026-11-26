package io.github.cgsaxto.energyops.verification;

import java.util.UUID;

/**
 * A resolved case of a type that isn't verified from readings yet (Phase 6e: AFTER_HOURS_BASELOAD_CREEP): its
 * verification is recorded as DEFERRED. The case stays MONITORING for the energy manager to close as unverified.
 *
 * @param assignee staff subject of the case's assignee when it was resolved
 * @param reason   why, for the history and the email
 */
public record VerificationDeferred(UUID verificationId, UUID caseId, String caseReference, UUID buildingId,
		String assignee, String caseType, String reason) {
}
