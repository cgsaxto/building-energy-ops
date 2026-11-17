package io.github.cgsaxto.energyops.analysis.internal;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/** BLD-01: a building's operating hours, set at creation or changed later, decide occupancy in its extracts. */
class OperatingHoursIT extends IntegrationTestSupport {

	static final LocalDate MON_5_OCT = LocalDate.of(2026, 10, 5);

	@Autowired
	ExtractBuilder extracts;

	@Autowired
	BuildingDirectory buildings;

	@Autowired
	JdbcClient jdbc;

	@Test
	void occupancyFollowsTheOperatingHoursAsCreatedAndAsChanged() {
		postJson("/api/v1/buildings", userToken("energy.manager"), """
				{"code":"OHA-01","name":"Early office","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport",
				 "openingTime":"07:00","closingTime":"19:00"}
				""");
		UUID building = jdbc.sql("SELECT id FROM building WHERE code = 'OHA-01'").query(UUID.class).single();
		assertThat(occupiedHours(building)).containsExactly(7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18);

		int status = send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/buildings/OHA-01"))
			.header("Authorization", "Bearer " + userToken("energy.manager")).header("Content-Type", "application/json")
			.PUT(HttpRequest.BodyPublishers.ofString("""
					{"name":"Early office","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport",
					 "openingTime":"09:00","closingTime":"17:30"}
					""")).build()).statusCode();
		assertThat(status).isEqualTo(200);

		// 17:00-18:00 starts before closing at 17:30, so it counts as occupied.
		assertThat(occupiedHours(building)).containsExactly(9, 10, 11, 12, 13, 14, 15, 16, 17);
	}

	/** Local hours of Monday 5 Oct 2026 (a working day) that the extract marks occupied. */
	private List<Integer> occupiedHours(UUID building) {
		byte[] gzip = extracts.build(buildings.building(building).orElseThrow(), MON_5_OCT, MON_5_OCT).gzip();
		int occupied = ExtractBuilder.COLUMNS.indexOf("occupied");
		try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip))) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().skip(1).map(l -> l.split(",", -1))
				.filter(row -> row[occupied].equals("true"))
				.map(row -> LocalDateTime.ofInstant(Instant.parse(row[0]), DublinTime.ZONE).getHour()).toList();
		}
		catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
