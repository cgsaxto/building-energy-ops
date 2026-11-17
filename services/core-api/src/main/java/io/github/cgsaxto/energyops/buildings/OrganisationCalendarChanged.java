package io.github.cgsaxto.energyops.buildings;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * An organisation non-working day was added or removed (BLD-05); recorded by the audit module (AUD-01).
 *
 * @param action NON_WORKING_DAY_SET (added, or its note changed) or NON_WORKING_DAY_REMOVED
 * @param actor  the acting user's subject
 */
public record OrganisationCalendarChanged(UUID id, String action, LocalDate day, String note, String actor,
		Instant at) {
}
