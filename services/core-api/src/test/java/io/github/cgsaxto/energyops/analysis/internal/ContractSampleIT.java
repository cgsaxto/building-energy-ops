package io.github.cgsaxto.energyops.analysis.internal;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.internal.DetectionWindows.Window;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0021 acceptance condition 3. Production code ({@link AnalysisJobService#prepare}, {@link ExtractBuilder})
 * produces a sample job input for an isolated building and station; the committed copy in
 * {@code contracts/analysis/samples/java-detection/} is validated by the Python reader in its own test suite.
 * This test fails if the Java output drifts from the committed sample, so the sample is always real Java output.
 *
 * <p>Edge cases inside the sample: the 25 Oct 2026 clock change (25 local hours, ambiguous HDF rows rejected),
 * a 6-hour flatline (dq_flagged hours), and an hour without temperature (empty air_temp_c and weather_source).
 *
 * <p>Regenerate after an intended change: {@code ./mvnw verify -Dit.test=ContractSampleIT -Dcontract.samples.update=true}
 */
class ContractSampleIT extends IntegrationTestSupport {

	static final Path SAMPLE = Path.of("..", "..", "contracts", "analysis", "samples", "java-detection");

	static final UUID JOB = UUID.fromString("0192a000-0000-7000-8000-0000000c0de0");

	static final String MPRN = "10000000990";

	@Autowired
	AnalysisJobService jobs;

	@Autowired
	BuildingDirectory buildings;

	@Autowired
	ImportService imports;

	@Autowired
	JdbcClient jdbc;

	@Test
	void javaOutputMatchesTheCommittedCrossLanguageSample() throws Exception {
		UUID buildingId = seedIsolatedBuilding();

		AnalysisJobService.Prepared prepared = jobs.prepare(JOB, buildings.building(buildingId).orElseThrow(),
				new Window(LocalDate.of(2026, 10, 24), LocalDate.of(2026, 10, 25)));

		JsonNode manifest = Contracts.JSON.readTree(prepared.manifest());
		assertThat(Contracts.validate(manifest, "manifest.schema.json")).isEmpty();
		String csv = AnalysisJobIT.gunzip(prepared.extract().gzip());
		assertThat(csv).contains(",true,") // flatline hours are flagged
			.contains(",,,false\n");        // the hour without temperature: empty air_temp_c and weather_source
		assertThat(csv.lines().filter(l -> l.contains(",2026-10-25,")).count()).isEqualTo(25); // clock change

		if (Boolean.getBoolean("contract.samples.update")) {
			Files.createDirectories(SAMPLE);
			Files.write(SAMPLE.resolve("extract.csv.gz"), prepared.extract().gzip());
			Files.write(SAMPLE.resolve("manifest.json"), prepared.manifest());
			return;
		}
		assertThat(SAMPLE.resolve("manifest.json"))
			.as("sample missing; run with -Dcontract.samples.update=true and commit it").exists();
		// gzip bytes can differ between zlib builds, so compare content; the committed pair stays self-consistent
		// (its manifest hashes its own gzip), which the Python side checks.
		assertThat(csv).isEqualTo(AnalysisJobIT.gunzip(Files.readAllBytes(SAMPLE.resolve("extract.csv.gz"))));
		assertThat(withoutHash(manifest))
			.isEqualTo(withoutHash(Contracts.JSON.readTree(Files.readAllBytes(SAMPLE.resolve("manifest.json")))));
	}

	private UUID seedIsolatedBuilding() {
		jdbc.sql("""
				INSERT INTO weather_station (id, name, met_eireann_station_number, latitude, longitude)
				VALUES ('contract-sample', 'Contract sample', 99999, 51.9, -8.47) ON CONFLICT DO NOTHING
				""").update();
		postJson("/api/v1/buildings", userToken("energy.manager"), """
				{"code":"CSP-01","name":"Contract sample","latitude":51.9,"longitude":-8.47,"stationId":"contract-sample"}
				""");
		postJson("/api/v1/buildings/CSP-01/meters", userToken("energy.manager"), "{\"mprn\":\"" + MPRN + "\"}");

		// Readings 17-25 Oct: real HDF shape, with a 6-hour flatline on Tue 20 Oct (06:00-12:00 local starts).
		List<String> lines = new ArrayList<>(SyntheticHdf.lines(MPRN, LocalDate.of(2026, 10, 17),
				LocalDate.of(2026, 10, 25), "kW", false));
		for (int i = 0; i < lines.size(); i++) {
			String end = lines.get(i).substring(lines.get(i).lastIndexOf(',') + 1);
			if (end.startsWith("20-10-2026 ") && end.compareTo("20-10-2026 06:30") >= 0 && end.compareTo("20-10-2026 12:00") <= 0) {
				lines.set(i, lines.get(i).replaceFirst(",[0-9.]+,", ",1.400,"));
			}
		}
		upload("/api/v1/imports", ingestionToken("readings:write"), "sample.csv", SyntheticHdf.file(lines),
				Map.of("sourceAsOf", "2026-10-26T05:00:00Z"));
		imports.processPending();

		// Weather for every hour but one; values deterministic.
		Instant missing = Instant.parse("2026-10-22T12:00:00Z");
		for (Instant hour = Instant.parse("2026-10-16T23:00:00Z"); hour.isBefore(Instant.parse("2026-10-26T00:00:00Z"));
				hour = hour.plus(Duration.ofHours(1))) {
			if (!hour.equals(missing)) {
				BigDecimal temp = BigDecimal.valueOf(80 + hour.getEpochSecond() / 3600 % 50, 1);
				jdbc.sql("""
						INSERT INTO weather_observation (station_id, observed_at, source, air_temp_c, product, model,
						                                 data_version, retrieved_at)
						VALUES ('contract-sample', ?, 'MET_EIREANN', ?, 'sample', NULL, 'sample', now())
						ON CONFLICT DO NOTHING
						""").params(hour.atOffset(ZoneOffset.UTC), temp).update();
			}
		}
		return jdbc.sql("SELECT id FROM building WHERE code = 'CSP-01'").query(UUID.class).single();
	}

	private static JsonNode withoutHash(JsonNode manifest) {
		ObjectNode copy = (ObjectNode) manifest.deepCopy();
		((ObjectNode) copy.get("extract")).remove("sha256");
		return copy;
	}
}
