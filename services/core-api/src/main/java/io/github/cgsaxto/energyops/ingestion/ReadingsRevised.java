package io.github.cgsaxto.energyops.ingestion;

import java.util.List;
import java.util.UUID;

import io.github.cgsaxto.energyops.ingestion.ReadingsImported.AffectedMeter;

/**
 * The <em>effective</em> value or quality of existing intervals changed (ADR-0006, ADR-0020).
 * Verifications overlapping these days become stale (VER-06).
 */
public record ReadingsRevised(UUID batchId, List<AffectedMeter> meters) {

	public ReadingsRevised {
		meters = List.copyOf(meters);
	}
}
