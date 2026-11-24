package io.github.cgsaxto.energyops.cases.internal;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.cases.CaseSlaApproaching;
import io.github.cgsaxto.energyops.cases.CaseSlaBreached;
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

/** The daily SLA check, driven with chosen dates; other tests' cases share the database, so events are filtered. */
class CaseSlaIT extends IntegrationTestSupport {

	static final OrganisationCalendar CALENDAR = OrganisationCalendar.irish();

	static final List<Object> EVENTS = new CopyOnWriteArrayList<>();

	@TestConfiguration
	static class Config {

		@Bean
		Object slaRecorder() {
			return new Object() {
				@EventListener
				void approaching(CaseSlaApproaching e) {
					EVENTS.add(e);
				}

				@EventListener
				void breached(CaseSlaBreached e) {
					EVENTS.add(e);
				}
			};
		}
	}

	@Autowired
	CaseSlaJob job;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	ApplicationEventPublisher publisher;

	@Test
	void anAcknowledgeSlaIsAnnouncedApproachingThenBreachedOnceEach() throws Exception {
		Map<String, Object> c = openCase("CSL-01", "10000001020");
		LocalDate due = date(c, "ack_due_on");
		LocalDate dayBefore = lastWorkingDayBefore(due);

		check(dayBefore);
		check(dayBefore); // the job ran twice, or on two instances
		check(due);
		assertThat(notices(c)).containsExactly("APPROACHING ACKNOWLEDGE " + due);

		check(due.plusDays(1));
		check(due.plusDays(2));
		assertThat(notices(c)).containsExactly("APPROACHING ACKNOWLEDGE " + due, "BREACHED ACKNOWLEDGE " + due);
		CaseSlaBreached breached = EVENTS.stream().filter(CaseSlaBreached.class::isInstance)
			.map(CaseSlaBreached.class::cast).filter(e -> e.caseId().equals(c.get("id"))).findFirst().orElseThrow();
		assertThat(breached.assignee()).isEqualTo("0192a000-0000-7000-8000-000000020003"); // Aoife
		assertThat(breached.severity()).isEqualTo("HIGH");
		// Announced once each, not on every run.
		assertThat(EVENTS.stream().filter(e -> e instanceof CaseSlaApproaching a && a.caseId().equals(c.get("id"))))
			.hasSize(1);
		assertThat(EVENTS.stream().filter(e -> e instanceof CaseSlaBreached b && b.caseId().equals(c.get("id"))))
			.hasSize(1);
	}

	@Test
	void onceAcknowledgedTheResolveSlaRunsAndMonitoringStopsTheClock() throws Exception {
		Map<String, Object> c = openCase("CSL-02", "10000001021");
		String reference = (String) c.get("reference");
		String etag = get("/api/v1/cases/" + reference, userToken("fm.cork")).headers().firstValue("ETag").orElseThrow();
		assertThat(post(reference, "acknowledge", etag, null).statusCode()).isEqualTo(200);
		LocalDate resolveBy = date(c, "resolve_due_on");

		check(resolveBy.plusDays(1));
		assertThat(notices(c)).containsExactly("BREACHED RESOLVE " + resolveBy);

		String etag2 = get("/api/v1/cases/" + reference, userToken("fm.cork")).headers().firstValue("ETag").orElseThrow();
		assertThat(post(reference, "resolve", etag2, "{\"rootCause\":\"HVAC_SCHEDULE\",\"actionTaken\":\"Fixed\"}")
			.statusCode()).isEqualTo(200);
		check(resolveBy.plusDays(30));
		assertThat(notices(c)).containsExactly("BREACHED RESOLVE " + resolveBy); // MONITORING: nothing more
	}

	@Test
	void organisationNonWorkingDaysCountWhenWarning() throws Exception {
		Map<String, Object> c = openCase("CSL-04", "10000001023");
		LocalDate due = date(c, "resolve_due_on"); // a later date than the acknowledge SLA's, with room before it
		LocalDate closed = lastWorkingDayBefore(due);
		LocalDate twoBefore = lastWorkingDayBefore(closed);
		jdbc.sql("INSERT INTO organisation_non_working_day (day, note, created_at) VALUES (?, 'Office closed', now())")
			.param(closed).update();
		try {
			String reference = (String) c.get("reference");
			String etag = get("/api/v1/cases/" + reference, userToken("fm.cork")).headers().firstValue("ETag")
				.orElseThrow();
			assertThat(post(reference, "acknowledge", etag, null).statusCode()).isEqualTo(200);

			check(twoBefore); // the next working day is the due date now that the day between is closed

			assertThat(notices(c)).containsExactly("APPROACHING RESOLVE " + due);
		}
		finally {
			jdbc.sql("DELETE FROM organisation_non_working_day WHERE day = ?").param(closed).update();
		}
	}

	@Test
	void theScheduledEntryPointRunsThroughTheProxiedBean() throws Exception {
		Map<String, Object> c = openCase("CSL-03", "10000001022");
		LocalDate due = date(c, "ack_due_on");
		Instant later = DublinTime.startOfDay(due.plusDays(1)).plus(Duration.ofHours(8));

		new CaseSlaJob.Schedule(job, Optional.of(Clock.fixed(later, ZoneOffset.UTC))).run();

		assertThat(notices(c)).containsExactly("BREACHED ACKNOWLEDGE " + due);
	}

	// --- Helpers ------------------------------------------------------------------------------------

	private void check(LocalDate today) {
		job.check(today, DublinTime.startOfDay(today).plus(Duration.ofHours(8)));
	}

	private List<String> notices(Map<String, Object> c) {
		return jdbc.sql("SELECT notice, sla, due_on FROM case_sla_notice WHERE case_id = ? ORDER BY noticed_at, notice")
			.param(c.get("id")).query((rs, n) -> rs.getString(1) + " " + rs.getString(2) + " " + rs.getString(3))
			.list();
	}

	private static LocalDate lastWorkingDayBefore(LocalDate day) {
		LocalDate d = day.minusDays(1);
		while (!CALENDAR.isWorkingDay(d)) {
			d = d.minusDays(1);
		}
		return d;
	}

	private static LocalDate date(Map<String, Object> c, String column) {
		return ((java.sql.Date) c.get(column)).toLocalDate();
	}

	private Map<String, Object> openCase(String code, String mprn) throws InterruptedException {
		String manager = userToken("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		postJson("/api/v1/buildings/" + code + "/meters", manager, "{\"mprn\":\"" + mprn + "\"}");
		send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/buildings/" + code
				+ "/assignments/fm.cork")).header("Authorization", "Bearer " + manager)
			.PUT(HttpRequest.BodyPublishers.noBody()).build());
		UUID building = jdbc.sql("SELECT id FROM building WHERE code = ?").param(code).query(UUID.class).single();
		AnomalyDetected event = new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(), building,
				"NON_WORKING_DAY_HIGH_USAGE", LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 4), List.of(),
				new BigDecimal("460"), new BigDecimal("125"), new BigDecimal("335"), new BigDecimal("2.68"), null);
		tx.executeWithoutResult(s -> publisher.publishEvent(event));
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		while (jdbc.sql("SELECT count(*) FROM anomaly_case WHERE building_id = ?").param(building).query(Long.class)
			.single() == 0) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("no case for " + code);
			}
			Thread.sleep(100);
		}
		return jdbc.sql("SELECT * FROM anomaly_case WHERE building_id = ?").param(building).query().singleRow();
	}

	private java.net.http.HttpResponse<String> post(String ref, String action, String ifMatch, String body) {
		return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/cases/" + ref + "/" + action))
			.header("Authorization", "Bearer " + userToken("fm.cork")).header("Content-Type", "application/json")
			.header("If-Match", ifMatch)
			.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
			.build());
	}
}
