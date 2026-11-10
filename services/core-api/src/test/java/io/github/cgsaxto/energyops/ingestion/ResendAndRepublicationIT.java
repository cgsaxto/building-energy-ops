package io.github.cgsaxto.energyops.ingestion;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0020 "Resends and republications", end to end with HDF files: a resend of the same source version
 * is a duplicate and returns the existing batch; identical bytes with an explicitly newer source version
 * are a republication that goes through the revision flow.
 */
class ResendAndRepublicationIT extends IntegrationTestSupport {

	private static final String MPRN = "10000000811";

	private static final LocalDate DAY = LocalDate.of(2026, 2, 10);

	private static final String SUN = "2026-02-08T05:00:00Z";

	private static final String MON = "2026-02-09T05:00:00Z";

	private static final String TUE = "2026-02-10T05:00:00Z";

	private static final String WED = "2026-02-11T05:00:00Z";

	@Autowired
	ImportService importService;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	S3Client s3;

	private HttpResponse<String> send(String content, String sourceAsOf) {
		return upload("/api/v1/imports", ingestionToken("readings:write"), "brightwater-crk.csv", content,
				sourceAsOf == null ? Map.of() : Map.of("sourceAsOf", sourceAsOf));
	}

	private static String id(HttpResponse<String> response) {
		return JSON.readTree(response.body()).get("id").asString();
	}

	private JsonNode batch(String id) {
		return JSON.readTree(get("/api/v1/imports/" + id, userToken("energy.manager")).body());
	}

	/** Effective kWh per interval of the day, in time order. */
	private List<BigDecimal> effectiveValues() {
		return jdbc.sql("""
				SELECT c.kwh FROM meter_reading_current c JOIN meter m ON m.id = c.meter_id
				WHERE m.mprn = ? ORDER BY c.interval_start
				""").param(MPRN).query(BigDecimal.class).list();
	}

	private static List<BigDecimal> kwhOf(String hdf) {
		// Import rows only, kW -> kWh, sorted by time (rows are newest first in the file).
		List<String> imports = hdf.lines().filter(l -> l.contains("Active Import")).toList().reversed();
		return imports.stream().map(l -> new BigDecimal(l.split(",")[1]).multiply(new BigDecimal("0.5")))
			.collect(Collectors.toList());
	}

	@Test
	void resendReturnsTheExistingBatchWhileAnExplicitlyNewerRepublicationIsRevised() {
		assertThat(postJson("/api/v1/buildings/CRK-01/meters", userToken("energy.manager"), "{\"mprn\":\"" + MPRN + "\"}")
			.statusCode()).isEqualTo(201);
		String fileA = SyntheticHdf.file(SyntheticHdf.lines(MPRN, DAY, DAY, "kW", true));
		String fileB = fileA.lines()
			.map(l -> l.contains("Active Import")
					? l.replaceFirst(",([0-9.]+),", "," + new BigDecimal(l.split(",")[1]).add(BigDecimal.ONE).toPlainString() + ",")
					: l)
			.collect(Collectors.joining("\n", "", "\n"));

		// 1. File A, source version Monday.
		HttpResponse<String> first = send(fileA, MON);
		assertThat(first.statusCode()).isEqualTo(202);
		String batchA = id(first);
		importService.processPending();
		assertThat(batch(batchA).at("/rows/new").asInt()).isEqualTo(48);

		// 2. Resends of the same source version are duplicates: plain, explicit same, explicit older.
		for (String version : new String[] { null, MON, SUN }) {
			HttpResponse<String> resend = send(fileA, version);
			assertThat(resend.statusCode()).as("resend with sourceAsOf=%s", version).isEqualTo(200);
			assertThat(id(resend)).isEqualTo(batchA);
		}

		// 3. File B (different values), source version Tuesday: revises every interval.
		String batchB = id(send(fileB, TUE));
		importService.processPending();
		assertThat(batch(batchB).at("/rows/revised").asInt()).isEqualTo(48);
		assertThat(effectiveValues()).usingElementComparator(BigDecimal::compareTo).containsExactlyElementsOf(kwhOf(fileB));

		// 4. File A republished as an explicitly newer version (Wednesday): a new batch through the revision flow.
		HttpResponse<String> republication = send(fileA, WED);
		assertThat(republication.statusCode()).isEqualTo(202);
		String batchC = id(republication);
		assertThat(batchC).isNotEqualTo(batchA);
		importService.processPending();
		JsonNode c = batch(batchC);
		assertThat(c.get("status").asString()).isEqualTo("COMPLETED");
		assertThat(c.get("sourceAsOfExplicit").asBoolean()).isTrue();
		assertThat(c.at("/rows/revised").asInt()).isEqualTo(48);

		// Final values: A's, because Wednesday is the newest source version.
		assertThat(effectiveValues()).usingElementComparator(BigDecimal::compareTo).containsExactlyElementsOf(kwhOf(fileA));

		// 5. A plain resend now returns the latest successful import of these bytes: the republication.
		HttpResponse<String> laterResend = send(fileA, null);
		assertThat(laterResend.statusCode()).isEqualTo(200);
		assertThat(id(laterResend)).isEqualTo(batchC);

		// 6. The provider re-dropping the same file is a resend too (LastModified isn't an explicit version).
		String key = "meter-drop/brightwater-crk-again-" + System.nanoTime() + ".csv";
		s3.putObject(r -> r.bucket(BUCKET).key(key), RequestBody.fromString(fileA));
		postEmpty("/api/v1/imports/scan", userToken("energy.manager"));
		importService.processPending();

		Map<String, Long> batchesForA = jdbc.sql("""
				SELECT status, count(*) AS n FROM import_batch WHERE file_sha256 = ? GROUP BY status
				""").param(batch(batchA).get("fileSha256").asString())
			.query((rs, n) -> Map.entry(rs.getString("status"), rs.getLong("n"))).list().stream()
			.collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
		assertThat(batchesForA).isEqualTo(Map.of("COMPLETED", 2L)); // A and its republication C, nothing else
		assertThat(effectiveValues()).usingElementComparator(BigDecimal::compareTo).containsExactlyElementsOf(kwhOf(fileA));
		assertThat(jdbc.sql("""
				SELECT max(r.revision) FROM meter_reading r JOIN meter m ON m.id = r.meter_id WHERE m.mprn = ?
				""").param(MPRN).query(Integer.class).single()).isEqualTo(3); // A, B, C
	}
}
