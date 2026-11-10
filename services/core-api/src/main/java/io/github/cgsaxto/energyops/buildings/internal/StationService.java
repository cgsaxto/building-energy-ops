package io.github.cgsaxto.energyops.buildings.internal;

import java.util.List;

import io.github.cgsaxto.energyops.buildings.StationDirectory;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class StationService implements StationDirectory {

	private final JdbcClient jdbc;

	StationService(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public List<Station> stations() {
		return jdbc.sql("SELECT id, name, met_eireann_station_number, latitude, longitude FROM weather_station ORDER BY id")
			.query((rs, n) -> new Station(rs.getString("id"), rs.getString("name"), rs.getInt("met_eireann_station_number"),
					rs.getBigDecimal("latitude"), rs.getBigDecimal("longitude")))
			.list();
	}
}
