package io.github.cgsaxto.energyops.notification.internal;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.cases.CaseAssigned;
import io.github.cgsaxto.energyops.cases.CaseSlaBreached;
import io.github.cgsaxto.energyops.ingestion.DataQualityIssueFound;
import io.github.cgsaxto.energyops.ingestion.ImportFailed;
import io.github.cgsaxto.energyops.verification.VerificationCompleted;
import io.github.cgsaxto.energyops.verification.VerificationDeferred;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Emails (NOT-01) end to end: events → notification rows → one email per recipient and group → Mailpit. The sender
 * is driven with a time past the quiet period; Mailpit is shared, so each test looks for its own building code.
 */
class NotificationIT extends IntegrationTestSupport {

	static final String ENERGY_MANAGER = "0192a000-0000-7000-8000-000000020001";

	static final String AOIFE = "0192a000-0000-7000-8000-000000020003";

	@Autowired
	NotificationSender sender;

	@Autowired
	NotificationStore store;

	@Autowired
	NotificationProperties properties;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	ApplicationEventPublisher publisher;

	@Test
	void aoifeIsEmailedAboutHerNewHighCase() throws Exception {
		UUID building = building("NTA-01", "10000001030", "fm.cork");

		publish(anomaly(building, UUID.randomUUID()));
		awaitRows("NTA-01", 1);
		sendLater();

		JsonNode mail = awaitMail("NTA-01", "fm.cork@brightwater.example");
		assertThat(mail.get("Subject").asString()).matches("\\[EN-\\d{4}-\\d{4}] High case for NTA-01 assigned to you");
		String text = text(mail);
		assertThat(text).startsWith("Hello Aoife Demo,").contains("High usage on non-working days, HIGH severity")
			.contains("Acknowledge by ").contains("http://localhost/cases/EN-")
			.doesNotContain("/api/v1/cases/");
	}

	@Test
	void oneImportsCasesForABuildingShareOneEmail() throws Exception {
		UUID building = building("NTB-01", "10000001031");
		postJson("/api/v1/buildings/NTB-01/meters", userToken("energy.manager"), "{\"mprn\":\"10000001032\"}");
		UUID batch = UUID.randomUUID();
		for (String mprn : List.of("10000001031", "10000001032")) {
			UUID meter = jdbc.sql("SELECT id FROM meter WHERE mprn = ?").param(mprn).query(UUID.class).single();
			publish(new DataQualityIssueFound(UUID.randomUUID(), meter, building, "MISSING_INTERVALS",
					LocalDate.of(2026, 10, 13), batch));
		}
		awaitRows("NTB-01", 2);

		sendLater();

		List<JsonNode> mails = mails("NTB-01", "energy.manager@brightwater.example");
		assertThat(mails).hasSize(1); // a data-quality case per meter, one email
		assertThat(mails.getFirst().get("Subject").asString()).isEqualTo("2 cases for NTB-01 assigned to you");
		assertThat(text(mails.getFirst())).contains("2 cases have been assigned to you").contains("Data quality");
	}

	@Test
	void aBreachedSlaGoesToTheAssigneeAndTheEnergyManager() throws Exception {
		UUID building = building("NTC-01", "10000001033", "fm.cork");
		CaseSlaBreached breached = new CaseSlaBreached(UUID.randomUUID(), "EN-2026-9001", building, "HIGH",
				"ACKNOWLEDGE", LocalDate.of(2026, 11, 17), AOIFE);

		publish(breached);
		publish(breached); // redelivered: no second email
		awaitRows("NTC-01", 2);
		sendLater();

		for (String to : List.of("fm.cork@brightwater.example", "energy.manager@brightwater.example")) {
			JsonNode mail = awaitMail("NTC-01", to);
			assertThat(mail.get("Subject").asString()).isEqualTo("[EN-2026-9001] Acknowledgement overdue since Tue 17 Nov 2026");
		}
		assertThat(rows("NTC-01")).isEqualTo(2);
	}

	@Test
	void verificationResultsSaySeparatelyWhetherItRecoveredAndWhatItSaved() throws Exception {
		UUID building = building("NTH-01", "10000001035", "fm.cork");
		publish(completed(building, "EN-2026-9003", "RECOVERED", "INDICATIVE", false));
		publish(completed(building, "EN-2026-9004", "RECOVERED", "ESTIMATED", false));
		publish(completed(building, "EN-2026-9005", "INSUFFICIENT_DATA", "NOT_ESTIMABLE", true));
		awaitRows("NTH-01", 6); // each to Aoife and the energy manager
		sendLater();

		JsonNode indicative = awaitMail("EN-2026-9003", "fm.cork@brightwater.example");
		assertThat(indicative.get("Subject").asString()).isEqualTo("[EN-2026-9003] Verified: back to normal");
		assertThat(text(indicative)).contains("consumption is back to normal. The case is verified.")
			.contains("Indicative saving, based on 2 fault days: about 706.834 kWh")
			.contains("About 19210.0 kWh a year (EUR 4802.50), 4802.5 kg CO2.")
			.contains("No confidence interval is claimed.");
		assertThat(text(awaitMail("EN-2026-9004", "energy.manager@brightwater.example")))
			.contains("Estimated saving over the reporting period: 706.834 kWh (90 % CI 650.0 to 760.0).");
		JsonNode insufficient = awaitMail("EN-2026-9005", "fm.cork@brightwater.example");
		assertThat(insufficient.get("Subject").asString()).isEqualTo("[EN-2026-9005] Verification: not enough data yet");
		assertThat(text(insufficient)).contains("The reporting period is extended by a week.")
			.contains("No savings estimate");
	}

	private static VerificationCompleted completed(UUID building, String reference, String outcome, String savings,
			boolean extension) {
		return completed(building, reference, outcome, savings, extension, null);
	}

	private static VerificationCompleted completed(UUID building, String reference, String outcome, String savings,
			boolean extension, String previousOutcome) {
		boolean estimable = !savings.equals("NOT_ESTIMABLE");
		String reason = estimable ? null
				: outcome.equals("INSUFFICIENT_DATA") ? "INSUFFICIENT_DATA" : "FAULT_NOT_RECOVERED";
		boolean estimated = savings.equals("ESTIMATED");
		return new VerificationCompleted(UUID.randomUUID(), UUID.randomUUID(), reference, building, AOIFE,
				LocalDate.of(2026, 10, 9), LocalDate.of(2026, 10, 22), outcome, savings, reason, 2,
				estimable ? new BigDecimal("706.834") : null, estimated ? new BigDecimal("650.0") : null,
				estimated ? new BigDecimal("760.0") : null, estimable ? new BigDecimal("176.71") : null,
				estimable ? new BigDecimal("19210.0") : null, estimable ? new BigDecimal("4802.50") : null,
				estimable ? new BigDecimal("4802.5") : null, false, extension, previousOutcome);
	}

	@Test
	void aReRunAfterRevisedReadingsIsOnlyNewsIfTheOutcomeChanged() throws Exception {
		UUID building = building("NTI-01", "10000001036", "fm.cork");
		publish(completed(building, "EN-2026-9006", "RECOVERED", "INDICATIVE", false, "RECOVERED"));
		publish(completed(building, "EN-2026-9007", "NOT_RECOVERED", "NOT_ESTIMABLE", false, "RECOVERED"));
		awaitRows("EN-2026-9007", 2);
		Thread.sleep(1000);
		assertThat(rows("EN-2026-9006")).isZero(); // same outcome: nothing to tell
		sendLater();

		JsonNode changed = awaitMail("EN-2026-9007", "fm.cork@brightwater.example");
		assertThat(changed.get("Subject").asString()).isEqualTo("[EN-2026-9007] Verification: not recovered, case reopened");
		assertThat(text(changed)).contains("This replaces the earlier result (RECOVERED): readings in the period were revised.")
			.contains("Fault still present: no saving confirmed yet.")
			.doesNotContain("kWh");
	}

	@Test
	void aDeferredVerificationTellsTheAssigneeAndTheEnergyManagerToCloseItAfterChecking() throws Exception {
		UUID building = building("NTJ-01", "10000001037", "fm.cork");
		publish(new VerificationDeferred(UUID.randomUUID(), UUID.randomUUID(), "EN-2026-9008", building, AOIFE,
				"AFTER_HOURS_BASELOAD_CREEP", "Baseload creep isn't verified from readings yet: check on site."));
		awaitRows("EN-2026-9008", 2);
		sendLater();

		for (String to : List.of("fm.cork@brightwater.example", "energy.manager@brightwater.example")) {
			JsonNode mail = awaitMail("EN-2026-9008", to);
			assertThat(mail.get("Subject").asString())
				.isEqualTo("[EN-2026-9008] Resolved: verification deferred, close it as unverified after checking");
			assertThat(text(mail)).contains("(NTJ-01, Night-time base load creeping up) was resolved")
				.contains("check on site");
		}
	}

	@Test
	void aFailedImportIsReportedToTheEnergyManager() throws Exception {
		publish(new ImportFailed(UUID.randomUUID(), "HDF_kW_NTD-01_20261014.csv", "Unknown MPRN 10000009999"));
		awaitRows("NTD-01", 1);
		sendLater();

		JsonNode mail = awaitMail("NTD-01", "energy.manager@brightwater.example");
		assertThat(mail.get("Subject").asString()).isEqualTo("Import failed: HDF_kW_NTD-01_20261014.csv");
		assertThat(text(mail)).contains("Reason: Unknown MPRN 10000009999");
	}

	@Test
	void nothingIsSentDuringTheQuietPeriod() throws Exception {
		publish(new ImportFailed(UUID.randomUUID(), "NTE-01.csv", "Malformed header"));
		awaitRows("NTE-01", 1);

		sender.sendReady(Instant.now()); // the item is seconds old, the quiet period a minute
		assertThat(status("NTE-01")).containsExactly("PENDING");

		sendLater();
		assertThat(status("NTE-01")).containsExactly("SENT");
	}

	@Test
	void someoneWithoutAnAddressIsSkipped() throws Exception {
		jdbc.sql("""
				INSERT INTO staff_member (subject, username, roles) VALUES ('it-no-email', 'it.no.email', '{FACILITY_MANAGER}')
				ON CONFLICT DO NOTHING
				""").update();
		UUID building = building("NTF-01", "10000001034");

		publish(new CaseAssigned(UUID.randomUUID(), "EN-2026-9002", building, "it-no-email", null, "LOW", Instant.now()));

		awaitRows("NTF-01", 1);
		assertThat(status("NTF-01")).containsExactly("SKIPPED");
	}

	@Test
	void aFailedSendIsRetriedThenGivenUp() throws Exception {
		sendLater(); // so the failing sender below only meets this test's email
		publish(new ImportFailed(UUID.randomUUID(), "NTG-01.csv", "Malformed header"));
		awaitRows("NTG-01", 1);
		JavaMailSenderImpl down = new JavaMailSenderImpl() {
			@Override
			public void send(SimpleMailMessage... messages) {
				throw new MailSendException("SMTP unavailable");
			}
		};
		NotificationSender failing = new NotificationSender(store, down, properties, tx);
		Instant later = Instant.now().plus(Duration.ofMinutes(5));

		for (int run = 1; run < properties.maxAttempts(); run++) {
			failing.sendReady(later);
			assertThat(status("NTG-01")).as("after run " + run).containsExactly("PENDING");
		}
		failing.sendReady(later);
		assertThat(status("NTG-01")).containsExactly("FAILED");
		assertThat(jdbc.sql("SELECT last_error FROM notification WHERE payload::text LIKE '%NTG-01%'")
			.query(String.class).single()).contains("SMTP unavailable");
	}

	// --- Helpers ------------------------------------------------------------------------------------

	/**
	 * Past the quiet period, until nothing is left: other test classes leave pending rows (scheduling is off in
	 * tests), and one run handles at most {@link NotificationSender#GROUPS_PER_RUN} groups, oldest first.
	 */
	private void sendLater() {
		Instant later = Instant.now().plus(Duration.ofMinutes(5));
		while (sender.sendReady(later) > 0) {
			// next batch
		}
	}

	private void publish(Object event) {
		tx.executeWithoutResult(s -> publisher.publishEvent(event));
	}

	private UUID building(String code, String mprn, String... facilityManagers) {
		String manager = userToken("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		postJson("/api/v1/buildings/" + code + "/meters", manager, "{\"mprn\":\"" + mprn + "\"}");
		for (String fm : facilityManagers) {
			send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/buildings/" + code
					+ "/assignments/" + fm)).header("Authorization", "Bearer " + manager)
				.PUT(HttpRequest.BodyPublishers.noBody()).build());
		}
		return jdbc.sql("SELECT id FROM building WHERE code = ?").param(code).query(UUID.class).single();
	}

	private static AnomalyDetected anomaly(UUID building, UUID batch) {
		return new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(), building, "NON_WORKING_DAY_HIGH_USAGE",
				LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 4), List.of(), new BigDecimal("460"), new BigDecimal("125"),
				new BigDecimal("335"), new BigDecimal("2.68"), batch);
	}

	/** Rows are matched by the building code (or file name) in their payload. */
	private long rows(String marker) {
		return jdbc.sql("SELECT count(*) FROM notification WHERE payload::text LIKE ?").param("%" + marker + "%")
			.query(Long.class).single();
	}

	private List<String> status(String marker) {
		return jdbc.sql("SELECT status FROM notification WHERE payload::text LIKE ?").param("%" + marker + "%")
			.query(String.class).list();
	}

	private void awaitRows(String marker, int count) throws InterruptedException {
		await(() -> rows(marker) >= count, count + " notification rows for " + marker);
	}

	private List<JsonNode> mails(String marker, String to) {
		JsonNode all = JSON.readTree(send(HttpRequest.newBuilder(URI.create(mailpitUrl("/api/v1/messages?limit=500")))
			.GET().build()).body());
		return all.get("messages").valueStream()
			.filter(m -> m.get("Subject").asString().contains(marker)
					|| text(m).contains(marker))
			.filter(m -> m.get("To").valueStream().anyMatch(a -> a.get("Address").asString().equals(to)))
			.toList();
	}

	private JsonNode awaitMail(String marker, String to) throws InterruptedException {
		await(() -> !mails(marker, to).isEmpty(), "an email about " + marker + " to " + to);
		return mails(marker, to).getFirst();
	}

	private static String text(JsonNode message) {
		return JSON.readTree(send(HttpRequest.newBuilder(URI.create(mailpitUrl("/api/v1/message/"
				+ message.get("ID").asString()))).GET().build()).body()).get("Text").asString();
	}

	private static void await(BooleanSupplier condition, String what) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out waiting for " + what);
			}
			Thread.sleep(100);
		}
	}
}
