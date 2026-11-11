package io.github.cgsaxto.energyops.analysis.internal;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnalysisRequested;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ANA-01 end to end inside core-api: an import commits, the analysis listener plans windows, writes the
 * extract and manifest to S3, records the job and announces it.
 */
class AnalysisJobIT extends IntegrationTestSupport {

	static final List<AnalysisRequested> ANNOUNCED = new CopyOnWriteArrayList<>();

	@TestConfiguration
	static class RecordAnnouncements {

		@Bean
		Object analysisRequestedRecorder() {
			return new Object() {
				@EventListener
				void on(AnalysisRequested event) {
					ANNOUNCED.add(event);
				}
			};
		}
	}

	@Autowired
	ImportService imports;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	S3Client s3;

	private void newBuilding(String code, String mprn) {
		assertThat(postJson("/api/v1/buildings", userToken("energy.manager"), """
				{"code":"%s","name":"%s test","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code)).statusCode()).isEqualTo(201);
		assertThat(postJson("/api/v1/buildings/" + code + "/meters", userToken("energy.manager"),
				"{\"mprn\":\"" + mprn + "\"}").statusCode()).isEqualTo(201);
	}

	private void importDay(String mprn, LocalDate day) {
		assertThat(upload("/api/v1/imports", ingestionToken("readings:write"), "d.csv",
				SyntheticHdf.file(SyntheticHdf.lines(mprn, day, day, "kW", false)), Map.of()).statusCode()).isEqualTo(202);
		imports.processPending();
	}

	private List<Map<String, Object>> jobs(String code) {
		return jdbc.sql("""
				SELECT j.* FROM analysis_job j JOIN building b ON b.id = j.building_id WHERE b.code = ?
				ORDER BY j.created_at
				""").param(code).query().listOfRows();
	}

	private List<Map<String, Object>> awaitJobs(String code, int count) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		List<Map<String, Object>> found = jobs(code);
		while (found.size() < count && System.nanoTime() < deadline) {
			Thread.sleep(200); // the listener runs asynchronously after the import commits
			found = jobs(code);
		}
		return found;
	}

	private byte[] object(String key) {
		return s3.getObjectAsBytes(r -> r.bucket(BUCKET).key(key)).asByteArray();
	}

	@Test
	void sundaysImportCreatesAWeekendJobWithContractConformantInputs() throws Exception {
		newBuilding("AJA-01", "10000000951");

		importDay("10000000951", LocalDate.of(2026, 10, 4)); // a Sunday

		List<Map<String, Object>> jobs = awaitJobs("AJA-01", 1);
		assertThat(jobs).hasSize(1);
		Map<String, Object> job = jobs.getFirst();
		assertThat(job.get("status")).isEqualTo("QUEUED");
		assertThat(job.get("evaluation_from").toString()).isEqualTo("2026-10-03");
		assertThat(job.get("evaluation_to").toString()).isEqualTo("2026-10-04");
		assertThat(job.get("training_from").toString()).isEqualTo("2026-08-08");
		assertThat(job.get("training_to").toString()).isEqualTo("2026-10-02");

		JsonNode manifest = Contracts.JSON.readTree(object(job.get("manifest_key").toString()));
		assertThat(Contracts.validate(manifest, "manifest.schema.json")).isEmpty();
		byte[] gzip = object(manifest.at("/extract/object_key").asString());
		assertThat(ExtractBuilder.sha256(gzip)).isEqualTo(manifest.at("/extract/sha256").asString());
		List<String> lines = gunzip(gzip).lines().toList();
		assertThat(lines.getFirst()).isEqualTo(String.join(",", Contracts.extractColumns()));
		assertThat(lines).hasSize(1 + 58 * 24); // 8 Aug - 4 Oct, no clock change
		assertThat(manifest.at("/extract/rows").asInt()).isEqualTo(58 * 24);

		awaitAnnounced(job.get("id").toString());
	}

	@Test
	void weekdayImportCreatesNoDetectionJob() throws Exception {
		newBuilding("AJB-01", "10000000952");

		importDay("10000000952", LocalDate.of(2026, 10, 7)); // a Wednesday
		Thread.sleep(1500);

		assertThat(jobs("AJB-01")).isEmpty();
	}

	private void awaitAnnounced(String jobId) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (ANNOUNCED.stream().noneMatch(e -> e.jobId().toString().equals(jobId)) && System.nanoTime() < deadline) {
			Thread.sleep(100);
		}
		assertThat(ANNOUNCED).anySatisfy(e -> {
			assertThat(e.jobId().toString()).isEqualTo(jobId);
			assertThat(e.manifestKey()).isEqualTo("jobs/" + jobId + "/manifest.json");
		});
	}

	static String gunzip(byte[] gzip) throws IOException {
		try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip))) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
