package io.github.cgsaxto.energyops.cases.domain;

/** The subject is the building for consumption anomalies and the meter for {@code DATA_QUALITY} (CASE-01). */
public enum CaseType {
	NON_WORKING_DAY_HIGH_USAGE, AFTER_HOURS_BASELOAD_CREEP, DATA_QUALITY;

	public boolean perMeter() {
		return this == DATA_QUALITY;
	}

	/**
	 * Whether a resolved case of this type is verified from readings. Baseload creep's verification is deferred
	 * (Phase 6e): its recovery, the night-time base load back down, needs rules of its own. Such a case waits in
	 * MONITORING for the energy manager to close it as unverified.
	 */
	public boolean verifiable() {
		return this != AFTER_HOURS_BASELOAD_CREEP;
	}
}
