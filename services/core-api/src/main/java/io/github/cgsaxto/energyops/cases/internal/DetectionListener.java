package io.github.cgsaxto.energyops.cases.internal;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.cases.domain.CaseType;
import io.github.cgsaxto.energyops.cases.internal.CaseOpeningService.Detection;
import io.github.cgsaxto.energyops.cases.internal.CaseRepository.Occurrence;
import io.github.cgsaxto.energyops.cases.internal.CaseRepository.Source;
import io.github.cgsaxto.energyops.ingestion.DataQualityIssueFound;

import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Turns detections into cases. Runs after the detecting transaction commits, in its own; a failure leaves the
 * event publication incomplete for Spring Modulith to retry, and a retry adds nothing twice (CaseOpeningService).
 */
@Component
class DetectionListener {

	private final CaseOpeningService opening;

	DetectionListener(CaseOpeningService opening) {
		this.opening = opening;
	}

	@ApplicationModuleListener
	void on(AnomalyDetected event) {
		CaseType type = CaseType.valueOf(event.type());
		BigDecimal cost = opening.weeklyCost(event.buildingId(), event.firstDay(), event.excessKwh());
		opening.record(new Detection(type, event.buildingId(), null,
				new Occurrence(Source.ANOMALY_CANDIDATE, event.candidateId(), event.firstDay(), event.lastDay(),
						event.unassessedDays(), event.excessKwh(), cost, null),
				opening.severityFor(cost), event.batchId(),
				Map.of("candidate", event.candidateId().toString(), "firstDay", event.firstDay().toString(),
						"lastDay", event.lastDay().toString(), "unassessedDays",
						event.unassessedDays().stream().map(LocalDate::toString).toList(), "excessKwh",
						event.excessKwh().toPlainString(), "estCostEurPerWeek", cost.toPlainString())));
	}

	@ApplicationModuleListener
	void on(DataQualityIssueFound event) {
		opening.record(new Detection(CaseType.DATA_QUALITY, event.buildingId(), event.meterId(),
				new Occurrence(Source.DATA_QUALITY_FINDING, event.findingId(), event.day(), event.day(), List.of(),
						null, null, event.type()),
				opening.dataQualitySeverity(), event.batchId(),
				Map.of("finding", event.findingId().toString(), "findingType", event.type(), "day",
						event.day().toString())));
	}
}
