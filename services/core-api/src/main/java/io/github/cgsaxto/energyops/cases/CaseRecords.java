package io.github.cgsaxto.energyops.cases;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Published query API: a case's facts for modules that act on cases without being part of them (verification
 * reports, VER-07). Scope is the caller's to check: {@code buildingId} is there for {@code BuildingScope}.
 */
public interface CaseRecords {

	Optional<CaseRecord> find(UUID caseId);

	Optional<CaseRecord> findByReference(String reference);

	/**
	 * @param rootCause  the latest resolution's, null before a case is resolved; likewise its note, action and time
	 */
	record CaseRecord(UUID id, String reference, String type, String severity, UUID buildingId, String rootCause,
			String rootCauseNote, String actionTaken, Instant resolvedAt) {
	}
}
