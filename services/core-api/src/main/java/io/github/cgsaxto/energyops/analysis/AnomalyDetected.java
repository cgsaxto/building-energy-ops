package io.github.cgsaxto.energyops.analysis;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * A new anomaly candidate (docs/analytics.md §3). The cases module opens or extends a case from it (Phase 4).
 * Announced once per building, type and day range; re-detections of the same range update the stored figures.
 *
 * @param firstDay       first day of the span, always a judged (flagged) day
 * @param lastDay        last day of the span, always a judged (flagged) day
 * @param unassessedDays days inside the span that couldn't be judged (INCOMPLETE_DATA): they bridge the run but
 *                       aren't evidence, and no kWh comes from them
 * @param batchId        the import whose readings triggered the job (null if the job wasn't triggered by an import)
 */
public record AnomalyDetected(UUID candidateId, UUID jobId, UUID buildingId, String type, LocalDate firstDay,
		LocalDate lastDay, List<LocalDate> unassessedDays, BigDecimal actualKwh, BigDecimal expectedKwh,
		BigDecimal excessKwh, BigDecimal score, UUID batchId) {

	public AnomalyDetected {
		unassessedDays = List.copyOf(unassessedDays);
	}

	/** The days with evidence: the span without the unassessed days. */
	public List<LocalDate> evidenceDays() {
		return firstDay.datesUntil(lastDay.plusDays(1)).filter(d -> !unassessedDays.contains(d)).toList();
	}
}
