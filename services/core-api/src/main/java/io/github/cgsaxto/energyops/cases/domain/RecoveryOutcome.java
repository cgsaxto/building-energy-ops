package io.github.cgsaxto.energyops.cases.domain;

/** VER-02. Only the recovery outcome moves a case (VER-04); the savings status never does. */
public enum RecoveryOutcome {
	RECOVERED, PARTIALLY_RECOVERED, NOT_RECOVERED, WORSENED, INSUFFICIENT_DATA
}
