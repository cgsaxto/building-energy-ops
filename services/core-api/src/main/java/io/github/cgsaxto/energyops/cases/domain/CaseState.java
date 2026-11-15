package io.github.cgsaxto.energyops.cases.domain;

/** docs/case-lifecycle.md. A case is open until it is CLOSED or DISMISSED (CASE-01). */
public enum CaseState {
	OPEN, ASSIGNED, INVESTIGATING, MONITORING, VERIFIED, CLOSED, DISMISSED;

	public boolean isOpen() {
		return this != CLOSED && this != DISMISSED;
	}
}
