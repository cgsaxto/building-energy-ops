package io.github.cgsaxto.energyops.cases.internal;

import java.util.Optional;
import java.util.UUID;

import io.github.cgsaxto.energyops.cases.CaseRecords;
import io.github.cgsaxto.energyops.cases.domain.AnomalyCase;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
class CaseRecordsQuery implements CaseRecords {

	private final CaseRepository cases;

	CaseRecordsQuery(CaseRepository cases) {
		this.cases = cases;
	}

	@Override
	public Optional<CaseRecord> find(UUID caseId) {
		return cases.find(caseId).map(CaseRecordsQuery::record);
	}

	@Override
	public Optional<CaseRecord> findByReference(String reference) {
		return cases.findByReference(reference).map(CaseRecordsQuery::record);
	}

	private static CaseRecord record(AnomalyCase c) {
		AnomalyCase.Snapshot s = c.snapshot();
		return new CaseRecord(s.id(), s.reference(), s.type().name(), s.severity().name(), s.buildingId(),
				s.rootCause() == null ? null : s.rootCause().name(), s.rootCauseNote(), s.actionTaken(), s.resolvedAt());
	}
}
