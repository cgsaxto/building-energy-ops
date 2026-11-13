package io.github.cgsaxto.energyops.buildings.internal;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.MeterDirectory;
import io.github.cgsaxto.energyops.buildings.Mprn;
import io.github.cgsaxto.energyops.shared.error.ConflictException;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
class BuildingService implements MeterDirectory, BuildingDirectory {

	private final BuildingRepository buildings;

	private final MeterRepository meters;

	private final JdbcClient jdbc;

	BuildingService(BuildingRepository buildings, MeterRepository meters, JdbcClient jdbc) {
		this.buildings = buildings;
		this.meters = meters;
		this.jdbc = jdbc;
	}

	@Override
	public Map<Mprn, MeterRef> findByMprns(Collection<Mprn> mprns) {
		if (mprns.isEmpty()) {
			return Map.of();
		}
		List<Meter> found = meters.findByMprnIn(mprns.stream().map(Mprn::value).toList());
		Map<UUID, Building> byId = buildings.findAllById(found.stream().map(Meter::buildingId).toList()).stream()
			.collect(Collectors.toMap(Building::id, Function.identity()));
		return found.stream().collect(Collectors.toMap(Meter::mprn,
				m -> new MeterRef(m.id(), m.buildingId(), byId.get(m.buildingId()).code(), m.mprn())));
	}

	@Override
	public java.util.Optional<BuildingInfo> building(UUID buildingId) {
		return buildings.findById(buildingId).map(this::info);
	}

	@Override
	public java.util.Optional<BuildingInfo> building(String code) {
		return buildings.findByCode(code).map(this::info);
	}

	private BuildingInfo info(Building b) {
		return new BuildingInfo(b.id(), b.code(), b.stationId(), b.openingTime(), b.closingTime(),
				meters.findByBuildingIdOrderByMprn(b.id()).stream().map(Meter::id).toList());
	}

	List<BuildingView> list() {
		List<Building> all = buildings.findAllByOrderByCode();
		Map<UUID, List<Meter>> metersByBuilding = meters.findByBuildingIdIn(all.stream().map(Building::id).toList())
			.stream().collect(Collectors.groupingBy(Meter::buildingId));
		return all.stream().map(b -> view(b, metersByBuilding.getOrDefault(b.id(), List.of()))).toList();
	}

	BuildingView get(String code) {
		Building building = buildings.findByCode(code)
			.orElseThrow(() -> new NotFoundException("No building with code " + code));
		return view(building, meters.findByBuildingIdOrderByMprn(building.id()));
	}

	@Transactional
	BuildingView create(String code, String name, String eircode, BigDecimal floorAreaM2, BigDecimal latitude,
			BigDecimal longitude, String stationId) {
		if (buildings.existsByCode(code)) {
			throw new ConflictException("Building " + code + " already exists");
		}
		boolean stationExists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM weather_station WHERE id = ?)")
			.param(stationId).query(Boolean.class).single();
		if (!stationExists) {
			throw new NotFoundException("No weather station " + stationId);
		}
		Building building = buildings.save(new Building(code, name, eircode, floorAreaM2, latitude, longitude, stationId));
		return view(building, List.of());
	}

	@Transactional
	BuildingView addMeter(String buildingCode, Mprn mprn, String serialNumber) {
		Building building = buildings.findByCode(buildingCode)
			.orElseThrow(() -> new NotFoundException("No building with code " + buildingCode));
		if (meters.existsByMprn(mprn.value())) {
			throw new ConflictException("MPRN " + mprn + " is already registered");
		}
		meters.save(new Meter(building.id(), mprn, serialNumber));
		return view(building, meters.findByBuildingIdOrderByMprn(building.id()));
	}

	private static BuildingView view(Building b, List<Meter> meters) {
		return new BuildingView(b.code(), b.name(), b.eircode(), b.floorAreaM2(), b.latitude(), b.longitude(),
				b.stationId(), b.openingTime(), b.closingTime(),
				meters.stream().map(m -> new BuildingView.MeterView(m.mprn().value(), m.serialNumber())).toList());
	}

	record BuildingView(String code, String name, String eircode, BigDecimal floorAreaM2, BigDecimal latitude,
			BigDecimal longitude, String stationId, LocalTime openingTime, LocalTime closingTime,
			List<MeterView> meters) {

		record MeterView(String mprn, String serialNumber) {
		}
	}
}
