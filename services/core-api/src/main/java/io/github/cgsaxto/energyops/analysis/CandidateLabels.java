package io.github.cgsaxto.energyops.analysis;

import java.util.Collection;
import java.util.UUID;

/**
 * Published command API: how people judged anomaly candidates (CASE-07). Labels are evaluation data (Phase 6) and
 * decide training exclusion (ANA-05): a candidate's days stay out of baseline training unless it is labelled
 * FALSE_POSITIVE.
 */
public interface CandidateLabels {

	/** @param label FALSE_POSITIVE, EXPECTED_ACTIVITY or DATA_ISSUE */
	void label(Collection<UUID> candidateIds, String label);
}
