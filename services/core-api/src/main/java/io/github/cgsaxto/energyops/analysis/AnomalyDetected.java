package io.github.cgsaxto.energyops.analysis;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A new anomaly candidate (docs/analytics.md §3). The cases module opens or extends a case from it (Phase 4).
 * Announced once per building, type and day range; re-detections of the same range update the stored figures.
 *
 * @param batchId the import whose readings triggered the job (null if the job wasn't triggered by an import)
 */
public record AnomalyDetected(UUID candidateId, UUID jobId, UUID buildingId, String type, LocalDate firstDay,
		LocalDate lastDay, BigDecimal actualKwh, BigDecimal expectedKwh, BigDecimal excessKwh, BigDecimal score,
		UUID batchId) {
}
