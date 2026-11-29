package io.github.cgsaxto.energyops.reports.internal;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.cases.CaseRecords;
import io.github.cgsaxto.energyops.reports.internal.ReportService.StoredReport;
import io.github.cgsaxto.energyops.staff.StaffDirectory;
import io.github.cgsaxto.energyops.verification.VerificationResults;
import io.github.cgsaxto.energyops.verification.VerificationTestSupport;

import org.springframework.beans.factory.annotation.Autowired;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * VER-07: a verification that completes gets its PDF report, stored in S3 with its SHA-256 and downloadable by the
 * people who may see the case (ADR-0024).
 */
class ReportIT extends VerificationTestSupport {

	static final HttpClient HTTP = HttpClient.newHttpClient();

	@Autowired
	ReportService reports;

	@Autowired
	S3Client s3;

	@Autowired
	VerificationResults verifications;

	@Autowired
	CaseRecords cases;

	@Autowired
	BuildingDirectory buildings;

	@Autowired
	StaffDirectory staff;

	/** Cork's story up to a recovered verification; returns the verification's id once its report exists. */
	private UUID reported(Fixture f) throws Exception {
		publish(result(running(f, REPORTING_END), "RECOVERED", verifiedDays()));
		UUID verification = (UUID) verification(f.building()).get("id");
		await(() -> reports.find(verification).isPresent(), "the report");
		return verification;
	}

	private HttpResponse<byte[]> download(String path, String token) throws IOException, InterruptedException {
		return HTTP.send(HttpRequest.newBuilder(URI.create(url(path))).header("Authorization", "Bearer " + token).GET()
			.build(), HttpResponse.BodyHandlers.ofByteArray());
	}

	private static String text(byte[] pdf) throws IOException {
		try (PDDocument doc = Loader.loadPDF(pdf)) {
			return new PDFTextStripper().getText(doc).replaceAll("\\s+", " ");
		}
	}

	@Test
	void aCompletedVerificationGetsAStoredReportCheckedByItsSha256() throws Exception {
		Fixture f = resolvedCase("RPA-01", "10000001301");
		UUID verification = reported(f);

		Map<String, Object> row = jdbc.sql("SELECT * FROM verification_report WHERE verification_id = ?")
			.param(verification).query().singleRow();
		assertThat(row.get("object_key"))
			.isEqualTo("reports/" + f.reference() + "/" + verification + "/" + row.get("sha256") + ".pdf");

		JsonNode listed = JSON.readTree(get("/api/v1/cases/" + f.reference() + "/reports", userToken("fm.cork")).body());
		assertThat(listed).hasSize(1);
		assertThat(listed.get(0).get("sha256").asString()).isEqualTo(row.get("sha256"));
		String href = listed.get(0).get("href").asString();

		HttpResponse<byte[]> pdf = download(href, userToken("fm.cork"));
		assertThat(pdf.statusCode()).isEqualTo(200);
		assertThat(pdf.headers().firstValue("Content-Type")).hasValue("application/pdf");
		assertThat(pdf.headers().firstValue("Content-Disposition").orElseThrow())
			.startsWith("attachment").contains(f.reference() + "-verification-");
		String sha = ReportService.sha256(pdf.body());
		assertThat(sha).isEqualTo(row.get("sha256"));
		assertThat(pdf.headers().firstValue("ETag")).hasValue("\"" + sha + "\"");
		assertThat(pdf.headers().firstValue("Repr-Digest"))
			.hasValue("sha-256=:" + Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha)) + ":");
		assertThat(s3.headObject(r -> r.bucket(BUCKET).key((String) row.get("object_key"))).metadata())
			.containsEntry("sha256", sha);

		String text = text(pdf.body());
		assertThat(text).contains("Did the fix work?", f.reference(), "RPA-01", "Recovered", "Indicative saving",
				"HVAC schedule", "Restored the weekend setback", "Aoife Demo", "Sat 3 Oct 2026 Before the fix",
				"verification " + verification);
	}

	@Test
	void reportsAreForThePeopleWhoMaySeeTheCase() throws Exception {
		Fixture f = resolvedCase("RPB-01", "10000001302");
		UUID verification = reported(f);
		String path = "/api/v1/cases/" + f.reference() + "/reports";

		assertThat(get(path, userToken("fm.dublin")).statusCode()).isEqualTo(403);
		assertThat(download(path + "/" + verification, userToken("fm.dublin")).statusCode()).isEqualTo(403);
		assertThat(download(path + "/" + verification, userToken("viewer")).statusCode()).isEqualTo(200);
		assertThat(download(path + "/" + verification, userToken("energy.manager")).statusCode()).isEqualTo(200);
		assertThat(get(path, null).statusCode()).isEqualTo(401);
		assertThat(download(path + "/" + UUID.randomUUID(), userToken("fm.cork")).statusCode()).isEqualTo(404);
		assertThat(get("/api/v1/cases/EN-1999-0001/reports", userToken("energy.manager")).statusCode()).isEqualTo(404);
	}

	@Test
	void aVerificationThatHasntRunHasNoReport() throws Exception {
		Fixture f = resolvedCase("RPC-01", "10000001303");
		UUID scheduled = (UUID) verification(f.building()).get("id");

		assertThat(reports.create(scheduled)).isFalse();
		assertThat(reports.find(scheduled)).isEmpty();
		assertThat(JSON.readTree(get("/api/v1/cases/" + f.reference() + "/reports", userToken("fm.cork")).body()))
			.isEmpty();
	}

	/**
	 * Two instances (or the listener and the catch-up) make the same report at once, at different times, so their
	 * PDFs differ. The worst order: both upload, the second last, and the first one's row wins. The row must
	 * still describe the file it points to.
	 */
	@Test
	void twoWritersAtOnceLeaveARowThatMatchesItsFile() throws Exception {
		Fixture f = resolvedCase("RPE-01", "10000001305");
		UUID verification = reported(f);
		jdbc.sql("DELETE FROM verification_report WHERE verification_id = ?").param(verification).update();
		CountDownLatch firstUploaded = new CountDownLatch(1);
		CountDownLatch secondUploaded = new CountDownLatch(1);
		CountDownLatch firstDone = new CountDownLatch(1);
		ReportService first = writer("2026-10-23T07:00:00Z", new ReportStore(s3, BUCKET) {
			@Override
			void put(String key, byte[] pdf, String sha256) {
				super.put(key, pdf, sha256);
				firstUploaded.countDown();
				waitFor(secondUploaded);
			}
		});
		ReportService second = writer("2026-10-23T08:00:00Z", new ReportStore(s3, BUCKET) {
			@Override
			void put(String key, byte[] pdf, String sha256) {
				waitFor(firstUploaded);
				super.put(key, pdf, sha256);
				secondUploaded.countDown();
				waitFor(firstDone);
			}
		});

		// A thread each: they wait for one another, and the common pool has only one on a machine with two CPUs (CI).
		try (ExecutorService writers = Executors.newFixedThreadPool(2)) {
			CompletableFuture<Boolean> a = CompletableFuture.supplyAsync(() -> first.create(verification), writers)
				.whenComplete((made, e) -> firstDone.countDown());
			CompletableFuture<Boolean> b = CompletableFuture.supplyAsync(() -> second.create(verification), writers);

			assertThat(a.get(60, TimeUnit.SECONDS)).isTrue();
			assertThat(b.get(60, TimeUnit.SECONDS)).isTrue();
		}
		StoredReport stored = reports.find(verification).orElseThrow();
		assertThat(stored.generatedAt()).isEqualTo(Instant.parse("2026-10-23T07:00:00Z")); // the first one's row
		HttpResponse<byte[]> pdf = download("/api/v1/cases/" + f.reference() + "/reports/" + verification,
				userToken("fm.cork"));
		assertThat(pdf.statusCode()).as(new String(pdf.body(), StandardCharsets.ISO_8859_1).lines().findFirst().orElse(""))
			.isEqualTo(200);
		assertThat(ReportService.sha256(pdf.body())).isEqualTo(stored.sha256());
		// The three files made here (the story's, which lost its row above, and these two) are all still there.
		assertThat(s3.listObjectsV2(r -> r.bucket(BUCKET).prefix("reports/" + f.reference() + "/")).contents())
			.hasSize(3);
	}

	/** A report service of another instance, with its own clock. */
	private ReportService writer(String now, ReportStore store) {
		return new ReportService(verifications, cases, buildings, staff, store, jdbc,
				Optional.of(Clock.fixed(Instant.parse(now), ZoneOffset.UTC)));
	}

	private static void waitFor(CountDownLatch latch) {
		try {
			if (!latch.await(30, TimeUnit.SECONDS)) {
				throw new IllegalStateException("the other writer didn't get there");
			}
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	@Test
	void theCatchUpMakesAMissedReportAndADownloadRefusesATamperedOne() throws Exception {
		Fixture f = resolvedCase("RPD-01", "10000001304");
		UUID verification = reported(f);
		String missed = reports.find(verification).orElseThrow().objectKey();
		ReportService later = writer(Instant.now().plusSeconds(3600).toString(), new ReportStore(s3, BUCKET));

		jdbc.sql("DELETE FROM verification_report WHERE verification_id = ?").param(verification).update();
		assertThat(later.catchUp(Instant.now().minusSeconds(3600))).isGreaterThanOrEqualTo(1);
		assertThat(reports.catchUp(Instant.now().minusSeconds(3600))).isZero(); // nothing left to make
		// Made at another time, so it is another file: the one to tamper with is the one the row points to now.
		String key = reports.find(verification).orElseThrow().objectKey();
		assertThat(key).isNotEqualTo(missed);

		s3.putObject(r -> r.bucket(BUCKET).key(key).contentType("application/pdf"),
				RequestBody.fromString("%PDF-1.7 not the report"));
		HttpResponse<byte[]> tampered = download("/api/v1/cases/" + f.reference() + "/reports/" + verification,
				userToken("fm.cork"));
		assertThat(tampered.statusCode()).isEqualTo(500);
		assertThat(new String(tampered.body())).contains("integrity");
	}
}
