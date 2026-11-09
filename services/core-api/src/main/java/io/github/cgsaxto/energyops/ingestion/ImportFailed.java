package io.github.cgsaxto.energyops.ingestion;

import java.util.UUID;

/** A batch was rejected as a whole; the energy manager is notified (NOT-01, Phase 4). */
public record ImportFailed(UUID batchId, String originalFilename, String reason) {
}
