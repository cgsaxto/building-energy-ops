package io.github.cgsaxto.energyops.buildings.internal;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import io.github.cgsaxto.energyops.shared.id.Uuids;

@Entity
@Table(name = "building")
class Building {

	@Id
	private UUID id;

	@Column(nullable = false, unique = true, updatable = false)
	private String code;

	@Column(nullable = false)
	private String name;

	private String eircode;

	@Column(name = "floor_area_m2")
	private BigDecimal floorAreaM2;

	@Column(nullable = false)
	private BigDecimal latitude;

	@Column(nullable = false)
	private BigDecimal longitude;

	@Column(name = "station_id", nullable = false)
	private String stationId;

	@Column(name = "opening_time", nullable = false)
	private LocalTime openingTime;

	@Column(name = "closing_time", nullable = false)
	private LocalTime closingTime;

	@Version
	private long version;

	protected Building() {
		// for JPA
	}

	Building(String code, String name, String eircode, BigDecimal floorAreaM2, BigDecimal latitude,
			BigDecimal longitude, String stationId) {
		this.id = Uuids.v7();
		this.code = code;
		this.name = name;
		this.eircode = eircode;
		this.floorAreaM2 = floorAreaM2;
		this.latitude = latitude;
		this.longitude = longitude;
		this.stationId = stationId;
		this.openingTime = LocalTime.of(8, 0);
		this.closingTime = LocalTime.of(18, 0);
	}

	/** BLD-01: every field but the code. Operating hours drive occupancy in analysis extracts. */
	void update(String name, String eircode, BigDecimal floorAreaM2, BigDecimal latitude, BigDecimal longitude,
			String stationId, LocalTime openingTime, LocalTime closingTime) {
		this.name = name;
		this.eircode = eircode;
		this.floorAreaM2 = floorAreaM2;
		this.latitude = latitude;
		this.longitude = longitude;
		this.stationId = stationId;
		this.openingTime = openingTime;
		this.closingTime = closingTime;
	}

	void operatingHours(LocalTime openingTime, LocalTime closingTime) {
		this.openingTime = openingTime;
		this.closingTime = closingTime;
	}

	UUID id() {
		return id;
	}

	String code() {
		return code;
	}

	String name() {
		return name;
	}

	String eircode() {
		return eircode;
	}

	BigDecimal floorAreaM2() {
		return floorAreaM2;
	}

	BigDecimal latitude() {
		return latitude;
	}

	BigDecimal longitude() {
		return longitude;
	}

	String stationId() {
		return stationId;
	}

	LocalTime openingTime() {
		return openingTime;
	}

	LocalTime closingTime() {
		return closingTime;
	}
}
