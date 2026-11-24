package io.github.cgsaxto.energyops.cases.internal;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.cases.CaseOccurrenceAdded;
import io.github.cgsaxto.energyops.cases.CaseOpened;
import io.github.cgsaxto.energyops.cases.domain.Severity;
import io.github.cgsaxto.energyops.cases.domain.Sla;
import io.github.cgsaxto.energyops.ingestion.DataQualityIssueFound;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Opening cases from detections (CASE-01, CASE-02, CASE-04, CASE-05, AUD-01). Events are published in a transaction,
 * as analysis and ingestion do, so the real module listener handles them after commit. Each test uses its own
 * building.
 */
class CaseOpeningIT extends IntegrationTestSupport {

	static final String ENERGY_MANAGER = "0192a000-0000-7000-8000-000000020001";

	static final String AOIFE = "0192a000-0000-7000-8000-000000020003";

	static final List<Object> EVENTS = new CopyOnWriteArrayList<>();

	@TestConfiguration
	static class Config {

		@Bean
		Object caseEventRecorder() {
			return new Object() {
				@EventListener
				void opened(CaseOpened e) {
					EVENTS.add(e);
				}

				@EventListener
				void occurrence(CaseOccurrenceAdded e) {
					EVENTS.add(e);
				}
			};
		}
	}

	@Autowired
	JdbcClient jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	ApplicationEventPublisher publisher;

	@Autowired
	CaseOpeningService opening;

	@Test
	void aCandidateOpensAHighCaseAssignedToTheBuildingsFacilityManager() throws Exception {
		UUID building = building("CSA-01", "10000000990", "fm.cork");
		UUID candidate = UUID.randomUUID();

		detect(anomaly(candidate, building, "2026-10-03", "2026-10-04", "335.349"));

		Map<String, Object> c = awaitCase(building);
		LocalDate today = DublinTime.localDate(Clock.systemUTC().instant());
		Sla sla = Sla.of(Severity.HIGH, today, OrganisationCalendar.irish());
		assertThat(c.get("state")).isEqualTo("ASSIGNED");
		assertThat(c.get("severity")).isEqualTo("HIGH"); // 335.349 kWh x EUR 0.25 (fallback rate) = EUR 83.84
		assertThat(c.get("assignee_subject")).isEqualTo(AOIFE);
		assertThat(c.get("reference").toString()).matches("EN-" + today.getYear() + "-\\d{4}");
		assertThat(((java.sql.Date) c.get("ack_due_on")).toLocalDate()).isEqualTo(sla.acknowledgeBy());
		assertThat(((java.sql.Date) c.get("resolve_due_on")).toLocalDate()).isEqualTo(sla.resolveBy());
		assertThat(history(c)).containsExactly("OPENED", "ASSIGN");
		Map<String, Object> occurrence = jdbc.sql("SELECT * FROM case_occurrence WHERE case_id = ?")
			.param(c.get("id")).query().singleRow();
		assertThat(occurrence.get("source")).isEqualTo("ANOMALY_CANDIDATE");
		assertThat(occurrence.get("source_id")).isEqualTo(candidate);
		assertThat((BigDecimal) occurrence.get("est_cost_eur")).isEqualByComparingTo("83.84");
		await(() -> EVENTS.stream().anyMatch(e -> e instanceof CaseOpened o && o.buildingId().equals(building)
				&& AOIFE.equals(o.assignee())), "CaseOpened");
	}

	@Test
	void theTariffsDayRatePricesTheExcess() throws Exception {
		UUID building = building("CSB-01", "10000000991", "fm.cork");
		jdbc.sql("""
				INSERT INTO tariff (id, building_id, valid_from, day_rate_eur_kwh, night_rate_eur_kwh, emission_factor_kg_kwh)
				VALUES (gen_random_uuid(), ?, DATE '2026-01-01', 0.10, 0.05, 0.25)
				""").param(building).update();

		detect(anomaly(UUID.randomUUID(), building, "2026-10-03", "2026-10-04", "335.349"));

		assertThat(awaitCase(building).get("severity")).isEqualTo("MEDIUM"); // EUR 33.53
	}

	@Test
	void aLaterCandidateIsAnOccurrenceOfTheOpenCaseAndCanRaiseItsSeverity() throws Exception {
		UUID building = building("CSC-01", "10000000992", "fm.cork");
		detect(anomaly(UUID.randomUUID(), building, "2026-10-03", "2026-10-04", "40")); // EUR 10: LOW
		Map<String, Object> first = awaitCase(building);
		assertThat(first.get("severity")).isEqualTo("LOW");

		detect(anomaly(UUID.randomUUID(), building, "2026-10-10", "2026-10-11", "400")); // EUR 100: HIGH

		await(() -> occurrences(first) == 2, "second occurrence");
		Map<String, Object> after = openCases(building).getFirst();
		assertThat(openCases(building)).hasSize(1);
		assertThat(after.get("severity")).isEqualTo("HIGH");
		assertThat(after.get("ack_due_on")).isEqualTo(first.get("ack_due_on")); // SLA from the opening
		assertThat(history(after)).containsExactly("OPENED", "ASSIGN", "OCCURRENCE_ADDED");
	}

	@Test
	void aRedeliveredDetectionAddsNothing() throws Exception {
		UUID building = building("CSD-01", "10000000993", "fm.cork");
		AnomalyDetected event = anomaly(UUID.randomUUID(), building, "2026-10-03", "2026-10-04", "300");

		detect(event);
		Map<String, Object> c = awaitCase(building);
		detect(event); // e.g. Spring Modulith resubmitting an incomplete publication
		Thread.sleep(1500);

		assertThat(occurrences(c)).isOne();
		assertThat(history(c)).containsExactly("OPENED", "ASSIGN");
		// Skipped, not refused: the unique index would also stop a second occurrence, but by failing the listener,
		// leaving a publication for Spring Modulith to retry for ever.
		assertThat(jdbc.sql("""
				SELECT count(*) FROM event_publication WHERE completion_date IS NULL AND serialized_event LIKE ?
				""").param("%" + event.candidateId() + "%").query(Long.class).single()).isZero();
	}

	@Test
	void concurrentDetectionsForOneBuildingOpenOneCase() throws Exception {
		UUID building = building("CSE-01", "10000000994", "fm.cork");
		CyclicBarrier start = new CyclicBarrier(4);
		try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
			List<Future<?>> runs = new java.util.ArrayList<>();
			for (int i = 0; i < 4; i++) {
				AnomalyDetected event = anomaly(UUID.randomUUID(), building, "2026-10-0" + (3 + i), "2026-10-0" + (3 + i),
						"100");
				runs.add(pool.submit(() -> {
					start.await();
					listenerCall(event);
					return null;
				}));
			}
			for (Future<?> run : runs) {
				run.get();
			}
		}

		List<Map<String, Object>> open = openCases(building);
		assertThat(open).hasSize(1);
		assertThat(occurrences(open.getFirst())).isEqualTo(4);
	}

	@Test
	void withoutExactlyOneFacilityManagerTheCaseWaitsOpen() throws Exception {
		UUID none = building("CSF-01", "10000000995");
		UUID two = building("CSG-01", "10000000996", "fm.cork", "fm.dublin");

		detect(anomaly(UUID.randomUUID(), none, "2026-10-03", "2026-10-04", "300"));
		detect(anomaly(UUID.randomUUID(), two, "2026-10-03", "2026-10-04", "300"));

		for (UUID building : List.of(none, two)) {
			Map<String, Object> c = awaitCase(building);
			assertThat(c.get("state")).isEqualTo("OPEN");
			assertThat(c.get("assignee_subject")).isNull();
			assertThat(history(c)).containsExactly("OPENED");
		}
	}

	@Test
	void aFacilityManagerWhoseRoleWasRevokedIsntPicked() throws Exception {
		jdbc.sql("""
				INSERT INTO staff_member (subject, username, roles) VALUES ('it-cases-fm', 'it.cases.fm', '{FACILITY_MANAGER}')
				ON CONFLICT DO NOTHING
				""").update();
		UUID building = building("CSH-01", "10000000997", "it.cases.fm");
		// Revoked: the directory has seen a newer token without the role, the assignment isn't removed yet.
		jdbc.sql("UPDATE staff_member SET roles = '{VIEWER}' WHERE subject = 'it-cases-fm'").update();

		detect(anomaly(UUID.randomUUID(), building, "2026-10-03", "2026-10-04", "300"));

		assertThat(awaitCase(building).get("state")).isEqualTo("OPEN");
	}

	@Test
	void dataQualityFindingsOpenOneCasePerMeterForTheEnergyManager() throws Exception {
		UUID building = building("CSI-01", "10000000998", "fm.cork");
		UUID meterA = meter("10000000998");
		postJson("/api/v1/buildings/CSI-01/meters", userToken("energy.manager"), "{\"mprn\":\"10000000999\"}");
		UUID meterB = meter("10000000999");

		detect(finding(meterA, building, "MISSING_INTERVALS", "2026-10-03"));
		detect(finding(meterA, building, "FLATLINE", "2026-10-04"));
		detect(finding(meterB, building, "MISSING_INTERVALS", "2026-10-03"));

		await(() -> openCases(building).size() == 2 && openCases(building).stream().mapToLong(this::occurrences)
			.sum() == 3, "two meter cases with three findings");
		for (Map<String, Object> c : openCases(building)) {
			assertThat(c.get("type")).isEqualTo("DATA_QUALITY");
			assertThat(c.get("severity")).isEqualTo("MEDIUM");
			assertThat(c.get("assignee_subject")).isEqualTo(ENERGY_MANAGER);
		}
		assertThat(openCases(building)).extracting(c -> c.get("meter_id")).containsExactlyInAnyOrder(meterA, meterB);
	}

	@Test
	void afterACaseIsDismissedTheNextDetectionOpensANewOne() throws Exception {
		UUID building = building("CSJ-01", "10000001000", "fm.cork");
		detect(anomaly(UUID.randomUUID(), building, "2026-10-03", "2026-10-04", "300"));
		Map<String, Object> first = awaitCase(building);
		jdbc.sql("""
				UPDATE anomaly_case SET state = 'DISMISSED', dismiss_reason = 'FALSE_POSITIVE', closing_note = 'test'
				WHERE id = ?
				""").param(first.get("id")).update();

		detect(anomaly(UUID.randomUUID(), building, "2026-10-10", "2026-10-11", "300"));

		await(() -> openCases(building).size() == 1, "a new open case");
		Map<String, Object> second = openCases(building).getFirst();
		assertThat(second.get("id")).isNotEqualTo(first.get("id"));
		assertThat(second.get("reference")).isNotEqualTo(first.get("reference"));
	}

	@Test
	void caseHistoryIsAppendOnly() throws Exception {
		UUID building = building("CSK-01", "10000001001", "fm.cork");
		detect(anomaly(UUID.randomUUID(), building, "2026-10-03", "2026-10-04", "300"));
		awaitCase(building);

		assertThatThrownBy(() -> jdbc.sql("UPDATE case_event SET kind = 'X'").update())
			.rootCause().hasMessageContaining("permission denied for table case_event");
		assertThatThrownBy(() -> jdbc.sql("DELETE FROM case_event").update())
			.rootCause().hasMessageContaining("permission denied for table case_event");
	}

	// --- Helpers ------------------------------------------------------------------------------------

	private UUID building(String code, String mprn, String... facilityManagers) {
		String manager = userToken("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		postJson("/api/v1/buildings/" + code + "/meters", manager, "{\"mprn\":\"" + mprn + "\"}");
		for (String fm : facilityManagers) {
			assertThat(send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/buildings/" + code
					+ "/assignments/" + fm)).header("Authorization", "Bearer " + manager)
				.PUT(HttpRequest.BodyPublishers.noBody()).build()).statusCode()).isEqualTo(204);
		}
		return jdbc.sql("SELECT id FROM building WHERE code = ?").param(code).query(UUID.class).single();
	}

	private UUID meter(String mprn) {
		return jdbc.sql("SELECT id FROM meter WHERE mprn = ?").param(mprn).query(UUID.class).single();
	}

	private static AnomalyDetected anomaly(UUID candidate, UUID building, String first, String last, String excess) {
		BigDecimal e = new BigDecimal(excess);
		return new AnomalyDetected(candidate, UUID.randomUUID(), building, "NON_WORKING_DAY_HIGH_USAGE",
				LocalDate.parse(first), LocalDate.parse(last), List.of(), e.add(BigDecimal.TEN), BigDecimal.TEN, e,
				new BigDecimal("2.5"), null);
	}

	private static DataQualityIssueFound finding(UUID meter, UUID building, String type, String day) {
		return new DataQualityIssueFound(UUID.randomUUID(), meter, building, type, LocalDate.parse(day), null);
	}

	/** Publishes in a transaction, as the detecting modules do; the listener runs after commit. */
	private void detect(Object event) {
		tx.executeWithoutResult(status -> publisher.publishEvent(event));
	}

	/** What the listener does, synchronously, so threads can race. */
	private void listenerCall(AnomalyDetected event) {
		new DetectionListener(opening).on(event);
	}

	private List<Map<String, Object>> openCases(UUID building) {
		return jdbc.sql("SELECT * FROM anomaly_case WHERE building_id = ? AND state NOT IN ('CLOSED', 'DISMISSED')")
			.param(building).query().listOfRows();
	}

	private Map<String, Object> awaitCase(UUID building) throws InterruptedException {
		await(() -> !openCases(building).isEmpty(), "a case for " + building);
		return openCases(building).getFirst();
	}

	private List<String> history(Map<String, Object> c) {
		return jdbc.sql("SELECT kind FROM case_event WHERE case_id = ? ORDER BY seq").param(c.get("id"))
			.query(String.class).list();
	}

	private long occurrences(Map<String, Object> c) {
		return jdbc.sql("SELECT count(*) FROM case_occurrence WHERE case_id = ?").param(c.get("id"))
			.query(Long.class).single();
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
