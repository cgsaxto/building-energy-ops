package io.github.cgsaxto.energyops.buildings;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/** Published API of the buildings module: the configured weather stations (used by weather import). */
public interface StationDirectory {

	List<Station> stations();

	default Optional<Station> station(String id) {
		return stations().stream().filter(s -> s.id().equals(id)).findFirst();
	}

	record Station(String id, String name, int metEireannStationNumber, BigDecimal latitude, BigDecimal longitude) {
	}
}
