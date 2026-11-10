package io.github.cgsaxto.energyops.ingestion;

import java.time.LocalDate;
import java.util.UUID;

/**
 * A new per-meter data-quality finding (DQ-01). The cases module opens one {@code DATA_QUALITY} case
 * per meter from it (DQ-02, Phase 4). IDs and codes only.
 *
 * @param type {@code MISSING_INTERVALS}, {@code FLATLINE} or {@code ESTIMATED_STREAK}
 */
public record DataQualityIssueFound(UUID findingId, UUID meterId, UUID buildingId, String type, LocalDate day,
		UUID batchId) {
}
