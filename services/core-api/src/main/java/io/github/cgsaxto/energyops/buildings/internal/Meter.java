package io.github.cgsaxto.energyops.buildings.internal;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import io.github.cgsaxto.energyops.buildings.Mprn;
import io.github.cgsaxto.energyops.shared.id.Uuids;

@Entity
@Table(name = "meter")
class Meter {

	@Id
	private UUID id;

	@Column(name = "building_id", nullable = false, updatable = false)
	private UUID buildingId;

	@Column(nullable = false, unique = true, updatable = false)
	private String mprn;

	@Column(name = "serial_number")
	private String serialNumber;

	@Column(name = "interval_minutes", nullable = false)
	private int intervalMinutes;

	protected Meter() {
		// for JPA
	}

	Meter(UUID buildingId, Mprn mprn, String serialNumber) {
		this.id = Uuids.v7();
		this.buildingId = buildingId;
		this.mprn = mprn.value();
		this.serialNumber = serialNumber;
		this.intervalMinutes = 30;
	}

	void serialNumber(String serialNumber) {
		this.serialNumber = serialNumber;
	}

	UUID id() {
		return id;
	}

	UUID buildingId() {
		return buildingId;
	}

	Mprn mprn() {
		return new Mprn(mprn);
	}

	String serialNumber() {
		return serialNumber;
	}
}
