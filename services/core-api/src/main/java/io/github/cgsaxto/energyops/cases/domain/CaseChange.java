package io.github.cgsaxto.energyops.cases.domain;

import java.util.Map;

/**
 * One entry of a case's history (case_event, AUD-01).
 *
 * @param kind    the action, or OPENED, OCCURRENCE_ADDED, REASSIGNED
 * @param from    null when the case is opened
 * @param subject the acting user; null for the system
 */
public record CaseChange(String kind, CaseState from, CaseState to, String subject, Map<String, Object> details) {

	public CaseChange {
		details = Map.copyOf(details);
	}
}
