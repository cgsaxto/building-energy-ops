package io.github.cgsaxto.energyops.buildings;

import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Published API of the buildings module: what analysis needs to know about a building. */
public interface BuildingDirectory {

	Optional<BuildingInfo> building(UUID buildingId);

	Optional<BuildingInfo> building(String code);

	/**
	 * @param openingTime start of operating hours on working days (Europe/Dublin)
	 * @param closingTime end of operating hours (exclusive)
	 */
	record BuildingInfo(UUID id, String code, String stationId, LocalTime openingTime, LocalTime closingTime,
			List<UUID> meterIds) {

		public BuildingInfo {
			meterIds = List.copyOf(meterIds);
		}
	}
}
