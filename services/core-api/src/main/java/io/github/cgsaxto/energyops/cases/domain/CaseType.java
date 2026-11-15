package io.github.cgsaxto.energyops.cases.domain;

/** The subject is the building for consumption anomalies and the meter for {@code DATA_QUALITY} (CASE-01). */
public enum CaseType {
	NON_WORKING_DAY_HIGH_USAGE, DATA_QUALITY;

	public boolean perMeter() {
		return this == DATA_QUALITY;
	}
}
