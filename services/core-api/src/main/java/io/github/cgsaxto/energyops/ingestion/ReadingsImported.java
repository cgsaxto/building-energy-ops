package io.github.cgsaxto.energyops.ingestion;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A batch added readings (new intervals, revisions or confirmations). Triggers analysis (Phase 3).
 * Carries IDs and dates only, never meter values or personal data.
 */
public record ReadingsImported(UUID batchId, List<AffectedMeter> meters) {

	public ReadingsImported {
		meters = List.copyOf(meters);
	}

	/** Local (Irish) days touched by the batch for one meter, inclusive. */
	public record AffectedMeter(UUID meterId, UUID buildingId, LocalDate firstDay, LocalDate lastDay) {
	}
}
