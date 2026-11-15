package io.github.cgsaxto.energyops.cases.domain;

/** Root-cause taxonomy (docs/case-lifecycle.md). {@code OTHER} needs a free-text explanation. */
public enum RootCause {
	HVAC_SCHEDULE, HVAC_FAULT, LIGHTING_SCHEDULE, EQUIPMENT_LEFT_ON, OCCUPANCY_CHANGE, METER_OR_DATA, OTHER
}
