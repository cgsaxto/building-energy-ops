package io.github.cgsaxto.energyops;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 6e-2, AFTER_HOURS_BASELOAD_CREEP through the case flow: a detection opens a case; its severity is one week's
 * impact at the tariff; resolving it defers verification (recorded, in the history, emailed), and the energy manager
 * can close it as unverified at once.
 */
class BaseloadCreepIT extends IntegrationTestSupport {

	@Autowired
	JdbcClient jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	ApplicationEventPublisher publisher;

	@Test
	void aCreepOpensACaseWeighedByOneWeekAndItsVerificationIsDeferredInTheCaseFlow() throws Exception {
		String manager = userToken("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"CRP-01","name":"CRP-01","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""");
		postJson("/api/v1/buildings/CRP-01/meters", manager, "{\"mprn\":\"10000001198\"}");
		send(HttpRequest.newBuilder(URI.create(url("/api/v1/buildings/CRP-01/assignments/fm.cork")))
			.header("Authorization", "Bearer " + manager).PUT(HttpRequest.BodyPublishers.noBody()).build());
		UUID building = jdbc.sql("SELECT id FROM building WHERE code = 'CRP-01'").query(UUID.class).single();

		// Night-time base load from 2.0 to 2.5 kW over 8 weeks: one week at the higher level is 0.5 x 168 = 84 kWh.
		AnomalyDetected creep = new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(), building,
				"AFTER_HOURS_BASELOAD_CREEP", LocalDate.of(2026, 8, 10), LocalDate.of(2026, 10, 4), List.of(),
				new BigDecimal("420.0"), new BigDecimal("336.0"), new BigDecimal("84.0"), new BigDecimal("0.25"), null);
		tx.executeWithoutResult(s -> publisher.publishEvent(creep));
		await(() -> !refs(building).isEmpty());
		String ref = refs(building).getFirst();

		// 1. The detection is a case, assigned like any building case.
		JsonNode c = detail(ref);
		assertThat(c.get("type").asString()).isEqualTo("AFTER_HOURS_BASELOAD_CREEP");
		assertThat(c.get("assignee").get("username").asString()).isEqualTo("fm.cork");
		// 2. Severity from one week's impact: 84 kWh at the EUR 0.25 fallback rate, EUR 21 a week: Medium (20-75).
		assertThat(c.get("severity").asString()).isEqualTo("MEDIUM");
		assertThat(c.get("occurrences").get(0).get("estCostEurPerWeek").decimalValue()).isEqualByComparingTo("21.00");

		String etag = etag(ref, "fm.cork");
		HttpResponse<String> acked = post(ref, "acknowledge", "fm.cork", etag, null);
		assertThat(acked.statusCode()).as(acked.body()).isEqualTo(200);
		HttpResponse<String> resolved = post(ref, "resolve", "fm.cork", acked.headers().firstValue("ETag").orElseThrow(),
				"""
						{"rootCause":"HVAC_SCHEDULE","actionTaken":"Night setback restored on the BMS",
						 "resolvedAt":"2026-10-06T10:00:00Z"}
						""");
		assertThat(resolved.statusCode()).as(resolved.body()).isEqualTo(200);

		// 3. Verification deferred, in the case flow: recorded, in the history, emailed; the case waits in MONITORING.
		await(() -> history(ref).contains("VERIFICATION_DEFERRED"));
		JsonNode after = detail(ref);
		assertThat(after.get("state").asString()).isEqualTo("MONITORING");
		JsonNode verification = after.get("verifications").get(0);
		assertThat(verification.get("status").asString()).isEqualTo("DEFERRED");
		assertThat(verification.get("deferralReason").asString()).contains("isn't verified from readings yet");
		assertThat(jdbc.sql("SELECT job_id FROM verification WHERE case_reference = ?").param(ref).query(UUID.class)
			.optional()).isEmpty();
		await(() -> recipients(ref).containsAll(List.of("fm.cork@brightwater.example",
				"energy.manager@brightwater.example")));

		HttpResponse<String> byAoife = post(ref, "close-unverified", "fm.cork", etag(ref, "fm.cork"),
				"{\"note\":\"Checked on site\"}");
		assertThat(byAoife.statusCode()).isEqualTo(403);
		HttpResponse<String> closed = post(ref, "close-unverified", "energy.manager", etag(ref, "energy.manager"),
				"{\"note\":\"Night load back to 2.0 kW, checked on site\"}");
		assertThat(closed.statusCode()).as(closed.body()).isEqualTo(200);
		assertThat(JSON.readTree(closed.body()).get("state").asString()).isEqualTo("CLOSED");
		assertThat(history(ref)).endsWith("RESOLVE", "VERIFICATION_DEFERRED", "CLOSE_UNVERIFIED");
	}

	private List<String> refs(UUID building) {
		return jdbc.sql("SELECT reference FROM anomaly_case WHERE building_id = ?").param(building).query(String.class)
			.list();
	}

	private List<String> history(String ref) {
		return jdbc.sql("""
				SELECT e.kind FROM case_event e JOIN anomaly_case c ON c.id = e.case_id WHERE c.reference = ? ORDER BY e.seq
				""").param(ref).query(String.class).list();
	}

	private List<String> recipients(String ref) {
		return jdbc.sql("""
				SELECT recipient_email FROM notification
				WHERE kind = 'VERIFICATION_DEFERRED' AND payload ->> 'reference' = ?
				""").param(ref).query(String.class).list();
	}

	private JsonNode detail(String ref) {
		HttpResponse<String> r = get("/api/v1/cases/" + ref, userToken("energy.manager"));
		assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
		return JSON.readTree(r.body());
	}

	private String etag(String ref, String user) {
		return get("/api/v1/cases/" + ref, userToken(user)).headers().firstValue("ETag").orElseThrow();
	}

	private HttpResponse<String> post(String ref, String action, String user, String ifMatch, String body) {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url("/api/v1/cases/" + ref + "/" + action)))
			.header("Authorization", "Bearer " + userToken(user)).header("Content-Type", "application/json")
			.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		if (ifMatch != null) {
			request.header("If-Match", ifMatch);
		}
		return send(request.build());
	}

	private String url(String path) {
		return "http://localhost:" + port + path;
	}

	private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("timed out");
			}
			Thread.sleep(100);
		}
	}
}
