package io.github.cgsaxto.energyops.cases.internal;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.analysis.AnomalyDetected;
import io.github.cgsaxto.energyops.cases.CaseResolved;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** The case API (CASE-03, CASE-06..08, NFR-07) over cases opened from detections. One building per test. */
class CaseApiIT extends IntegrationTestSupport {

	static final Map<String, String> TOKENS = new ConcurrentHashMap<>();

	static final List<CaseResolved> RESOLVED = new CopyOnWriteArrayList<>();

	@TestConfiguration
	static class Config {

		@Bean
		Object resolvedRecorder() {
			return new Object() {
				@EventListener
				void resolved(CaseResolved e) {
					RESOLVED.add(e);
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

	@Test
	void aoifeAcknowledgesAndResolvesHerCase() throws Exception {
		String ref = openCase("CAA-01", "10000001010", "fm.cork");

		HttpResponse<String> detail = get("/api/v1/cases/" + ref, token("fm.cork"));
		assertThat(detail.statusCode()).isEqualTo(200);
		String etag = detail.headers().firstValue("ETag").orElseThrow();
		JsonNode c = JSON.readTree(detail.body());
		assertThat(c.get("state").asString()).isEqualTo("ASSIGNED");
		assertThat(c.get("severity").asString()).isEqualTo("HIGH");
		assertThat(c.get("building").asString()).isEqualTo("CAA-01");
		assertThat(c.get("assignee").get("username").asString()).isEqualTo("fm.cork");
		assertThat(c.get("assignee").get("displayName").asString()).isEqualTo("Aoife Demo");
		assertThat(c.get("sla").get("status").asString()).isIn("ON_TRACK", "DUE_SOON", "DUE_TODAY");

		HttpResponse<String> acked = post(ref, "acknowledge", "fm.cork", etag, null);
		assertThat(acked.statusCode()).isEqualTo(200);
		assertThat(JSON.readTree(acked.body()).get("state").asString()).isEqualTo("INVESTIGATING");
		String etag2 = acked.headers().firstValue("ETag").orElseThrow();
		assertThat(etag2).isNotEqualTo(etag);

		HttpResponse<String> resolved = post(ref, "resolve", "fm.cork", etag2, """
				{"rootCause":"HVAC_SCHEDULE","actionTaken":"Restored the weekend setback",
				 "resolvedAt":"2026-10-08T13:10:00Z"}
				""");
		assertThat(resolved.statusCode()).as(resolved.body()).isEqualTo(200);
		JsonNode r = JSON.readTree(resolved.body());
		assertThat(r.get("state").asString()).isEqualTo("MONITORING");
		assertThat(r.get("resolution").get("rootCause").asString()).isEqualTo("HVAC_SCHEDULE");
		assertThat(r.get("sla").get("status").asString()).isEqualTo("NONE");

		JsonNode after = JSON.readTree(get("/api/v1/cases/" + ref, token("fm.cork")).body());
		assertThat(after.get("history").valueStream().map(h -> h.get("kind").asString()))
			.containsExactly("OPENED", "ASSIGN", "ACKNOWLEDGE", "RESOLVE");
		JsonNode resolveEntry = after.get("history").get(3);
		assertThat(resolveEntry.get("actor").get("username").asString()).isEqualTo("fm.cork");
		assertThat(resolveEntry.get("details").get("rootCause").asString()).isEqualTo("HVAC_SCHEDULE");
		assertThat(after.get("occurrences")).hasSize(1);
		assertThat(after.get("consumption")).hasSize(2 + 2 * CaseService.CONTEXT_DAYS); // 3-4 Oct, a week either side
		assertThat(after.get("consumption").get(0).get("date").asString()).isEqualTo("2026-09-26");

		await(() -> RESOLVED.stream().anyMatch(e -> e.reference().equals(ref)));
		CaseResolved event = RESOLVED.stream().filter(e -> e.reference().equals(ref)).findFirst().orElseThrow();
		assertThat(event.firstAffectedDay()).isEqualTo(LocalDate.of(2026, 10, 3));
		assertThat(event.lastAffectedDay()).isEqualTo(LocalDate.of(2026, 10, 4));
	}

	@Test
	void lifecycleActionsNeedTheCurrentEtag() throws Exception {
		String ref = openCase("CAB-01", "10000001011", "fm.cork");
		String etag = etag(ref, "fm.cork");

		assertThat(post(ref, "acknowledge", "fm.cork", null, null).statusCode()).isEqualTo(428);
		assertThat(post(ref, "acknowledge", "fm.cork", "\"99\"", null).statusCode()).isEqualTo(412);
		assertThat(post(ref, "acknowledge", "fm.cork", "W/" + etag, null).statusCode()).isEqualTo(200);
		// A second client still holding the old ETag is told to reload, not shown a conflict it can't explain.
		assertThat(post(ref, "acknowledge", "fm.cork", etag, null).statusCode()).isEqualTo(412);
	}

	@Test
	void illegalTransitionsAreConflictsAndOthersActionsAreForbidden() throws Exception {
		String ref = openCase("CAC-01", "10000001012", "fm.cork");
		String etag = etag(ref, "fm.cork");

		// Resolving needs INVESTIGATING first.
		assertThat(post(ref, "resolve", "fm.cork", etag, "{\"rootCause\":\"HVAC_FAULT\",\"actionTaken\":\"x\"}")
			.statusCode()).isEqualTo(409);
		// Only the assignee acknowledges; the energy manager isn't the assignee here.
		assertThat(post(ref, "acknowledge", "energy.manager", etag, null).statusCode()).isEqualTo(403);
		// Another building's facility manager can't even see it.
		assertThat(post(ref, "acknowledge", "fm.dublin", etag, null).statusCode()).isEqualTo(403);
		assertThat(get("/api/v1/cases/" + ref, token("fm.dublin")).statusCode()).isEqualTo(403);
		// Viewers read, never act.
		assertThat(get("/api/v1/cases/" + ref, token("viewer")).statusCode()).isEqualTo(200);
		assertThat(post(ref, "acknowledge", "viewer", etag, null).statusCode()).isEqualTo(403);
		assertThat(post(ref, "comments", "viewer", null, "{\"body\":\"hi\"}").statusCode()).isEqualTo(403);
		assertThat(get("/api/v1/cases/EN-1999-0001", token("energy.manager")).statusCode()).isEqualTo(404);
	}

	@Test
	void resolutionInputIsValidated() throws Exception {
		String ref = openCase("CAD-01", "10000001013", "fm.cork");
		String etag = post(ref, "acknowledge", "fm.cork", etag(ref, "fm.cork"), null).headers().firstValue("ETag")
			.orElseThrow();

		assertThat(post(ref, "resolve", "fm.cork", etag, "{\"actionTaken\":\"x\"}").statusCode()).isEqualTo(400);
		assertThat(post(ref, "resolve", "fm.cork", etag, "{\"rootCause\":\"OTHER\",\"actionTaken\":\"x\"}")
			.statusCode()).isEqualTo(400);
		assertThat(post(ref, "resolve", "fm.cork", etag, "{\"rootCause\":\"HVAC_FAULT\"}").statusCode()).isEqualTo(400);
		assertThat(post(ref, "resolve", "fm.cork", etag,
				"{\"rootCause\":\"HVAC_FAULT\",\"actionTaken\":\"x\",\"resolvedAt\":\"2099-01-01T00:00:00Z\"}")
			.statusCode()).isEqualTo(400);
		assertThat(post(ref, "resolve", "fm.cork", etag, "{\"rootCause\":\"GREMLINS\",\"actionTaken\":\"x\"}")
			.statusCode()).isEqualTo(400);
		assertThat(etag(ref, "fm.cork")).isEqualTo(etag); // nothing was written
	}

	@Test
	void theEnergyManagerAssignsAnOpenCaseToAnEligiblePersonAndDismissesAnother() throws Exception {
		String ref = openCase("CAE-01", "10000001014"); // no facility manager: waits OPEN
		String etag = etag(ref, "energy.manager");
		assertThat(JSON.readTree(get("/api/v1/cases/" + ref, token("energy.manager")).body()).get("state").asString())
			.isEqualTo("OPEN");

		// fm.galway doesn't look after CAE-01.
		assertThat(post(ref, "assign", "energy.manager", etag, "{\"username\":\"fm.galway\"}").statusCode())
			.isEqualTo(400);
		assertThat(post(ref, "assign", "fm.cork", etag, "{\"username\":\"energy.manager\"}").statusCode())
			.isEqualTo(403);
		HttpResponse<String> assigned = post(ref, "assign", "energy.manager", etag, "{\"username\":\"energy.manager\"}");
		assertThat(assigned.statusCode()).as(assigned.body()).isEqualTo(200);
		assertThat(JSON.readTree(assigned.body()).get("state").asString()).isEqualTo("ASSIGNED");

		String etag2 = assigned.headers().firstValue("ETag").orElseThrow();
		assertThat(post(ref, "dismiss", "energy.manager", etag2, "{\"reason\":\"EXPECTED_ACTIVITY\"}").statusCode())
			.isEqualTo(400); // a note is required
		HttpResponse<String> dismissed = post(ref, "dismiss", "energy.manager", etag2,
				"{\"reason\":\"EXPECTED_ACTIVITY\",\"note\":\"Saturday open day\"}");
		assertThat(dismissed.statusCode()).isEqualTo(200);
		JsonNode d = JSON.readTree(dismissed.body());
		assertThat(d.get("state").asString()).isEqualTo("DISMISSED");
		assertThat(d.get("dismissal").get("reason").asString()).isEqualTo("EXPECTED_ACTIVITY");
		assertThat(post(ref, "acknowledge", "energy.manager", dismissed.headers().firstValue("ETag").orElseThrow(), null)
			.statusCode()).isEqualTo(409);
	}

	@Test
	void commentsAreKeptWithTheirAuthor() throws Exception {
		String ref = openCase("CAF-01", "10000001015", "fm.cork");

		HttpResponse<String> created = post(ref, "comments", "fm.cork", null, "{\"body\":\" Checked the BMS. \"}");
		assertThat(created.statusCode()).isEqualTo(201);
		assertThat(post(ref, "comments", "fm.cork", null, "{\"body\":\"  \"}").statusCode()).isEqualTo(400);

		JsonNode comments = JSON.readTree(get("/api/v1/cases/" + ref, token("energy.manager")).body()).get("comments");
		assertThat(comments).hasSize(1);
		assertThat(comments.get(0).get("body").asString()).isEqualTo("Checked the BMS.");
		assertThat(comments.get(0).get("author").get("username").asString()).isEqualTo("fm.cork");
	}

	@Test
	void listsAreScopedFilteredAndPaged() throws Exception {
		String a = openCase("CAG-01", "10000001016", "fm.cork");
		String b = openCase("CAH-01", "10000001017", "fm.dublin");
		String c = openCase("CAI-01", "10000001018", "fm.cork");

		List<String> mine = refs(get("/api/v1/cases?mine=true&limit=100", token("fm.cork")));
		assertThat(mine).contains(a, c).doesNotContain(b);
		assertThat(refs(get("/api/v1/cases?limit=100", token("fm.cork")))).doesNotContain(b);
		assertThat(refs(get("/api/v1/cases?building=CAH-01", token("energy.manager")))).containsExactly(b);
		assertThat(get("/api/v1/cases?building=CAH-01", token("fm.cork")).statusCode()).isEqualTo(403);
		assertThat(refs(get("/api/v1/cases?building=CAG-01&state=DISMISSED", token("energy.manager")))).isEmpty();
		assertThat(refs(get("/api/v1/cases?building=CAG-01&state=ASSIGNED&state=OPEN", token("energy.manager"))))
			.containsExactly(a);

		// Newest first, one per page, until there's no next cursor.
		List<String> paged = new java.util.ArrayList<>();
		String cursor = null;
		do {
			JsonNode page = JSON.readTree(get("/api/v1/cases?mine=true&limit=1"
					+ (cursor == null ? "" : "&cursor=" + cursor), token("fm.cork")).body());
			page.get("items").valueStream().forEach(i -> paged.add(i.get("reference").asString()));
			cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asString();
		}
		while (cursor != null);
		assertThat(paged).containsSubsequence(c, a).doesNotHaveDuplicates().containsAll(mine);

		assertThat(get("/api/v1/cases?cursor=nonsense", token("fm.cork")).statusCode()).isEqualTo(400);
		assertThat(get("/api/v1/cases?limit=0", token("fm.cork")).statusCode()).isEqualTo(400);
		assertThat(get("/api/v1/cases?state=SOMETHING", token("fm.cork")).statusCode()).isEqualTo(400);
	}

	// --- Helpers ------------------------------------------------------------------------------------

	@Test
	void anOccurrenceShowsItsSpanTheDaysWithEvidenceAndTheDayThatCouldntBeJudged() throws Exception {
		String ref = openCase("CAZ-01", "10000001197", "fm.cork");
		UUID building = jdbc.sql("SELECT id FROM building WHERE code = 'CAZ-01'").query(UUID.class).single();
		// The fault still there on the clock-change weekend: 25 Oct couldn't be judged (6b-3).
		AnomalyDetected later = new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(), building,
				"NON_WORKING_DAY_HIGH_USAGE", LocalDate.of(2026, 10, 24), LocalDate.of(2026, 10, 26),
				List.of(LocalDate.of(2026, 10, 25)), new BigDecimal("469.367"), new BigDecimal("120.548"),
				new BigDecimal("348.819"), new BigDecimal("2.89"), null);
		tx.executeWithoutResult(s -> publisher.publishEvent(later));
		await(() -> JSON.readTree(get("/api/v1/cases/" + ref, token("fm.cork")).body()).get("occurrences").size() == 2);

		JsonNode detail = JSON.readTree(get("/api/v1/cases/" + ref, token("fm.cork")).body());
		JsonNode first = detail.get("occurrences").get(0);
		assertThat(first.get("evidenceDays").valueStream().map(JsonNode::asString))
			.containsExactly("2026-10-03", "2026-10-04");
		assertThat(first.get("unassessedDays")).isEmpty();
		JsonNode second = detail.get("occurrences").get(1);
		assertThat(second.get("firstDay").asString()).isEqualTo("2026-10-24");
		assertThat(second.get("lastDay").asString()).isEqualTo("2026-10-26");
		assertThat(second.get("evidenceDays").valueStream().map(JsonNode::asString))
			.containsExactly("2026-10-24", "2026-10-26");
		assertThat(second.get("unassessedDays").valueStream().map(JsonNode::asString)).containsExactly("2026-10-25");
		JsonNode added = detail.get("history").valueStream()
			.filter(h -> h.get("kind").asString().equals("OCCURRENCE_ADDED")).findFirst().orElseThrow();
		assertThat(added.get("details").get("unassessedDays").valueStream().map(JsonNode::asString))
			.containsExactly("2026-10-25");
	}

	@Test
	void theOverviewCountsOpenCasesBySlaStatusAndSeverity() throws Exception {
		openCase("CAO-01", "10000001196", "fm.cork");

		HttpResponse<String> response = get("/api/v1/overview", token("fm.cork"));
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		JsonNode b = JSON.readTree(response.body()).get("buildings").valueStream()
			.filter(n -> n.get("code").asString().equals("CAO-01")).findFirst().orElseThrow();
		JsonNode open = b.get("openCases");
		assertThat(open.get("total").asInt()).isOne();
		assertThat(open.get("bySeverity").get("HIGH").asInt()).isOne();
		assertThat(open.get("bySla").propertyNames()).hasSize(1)
			.containsAnyOf("ON_TRACK", "DUE_SOON", "DUE_TODAY", "BREACHED");
		assertThat(b.get("verifiedCases").asInt()).isZero();
	}

	/** A building with one meter and these facility managers, and a High case from a fault weekend. */
	private String openCase(String code, String mprn, String... facilityManagers) throws InterruptedException {
		String manager = token("energy.manager");
		postJson("/api/v1/buildings", manager, """
				{"code":"%s","name":"%s","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""".formatted(code, code));
		postJson("/api/v1/buildings/" + code + "/meters", manager, "{\"mprn\":\"" + mprn + "\"}");
		for (String fm : facilityManagers) {
			send(HttpRequest.newBuilder(URI.create(url("/api/v1/buildings/" + code + "/assignments/" + fm)))
				.header("Authorization", "Bearer " + manager).PUT(HttpRequest.BodyPublishers.noBody()).build());
		}
		UUID building = jdbc.sql("SELECT id FROM building WHERE code = ?").param(code).query(UUID.class).single();
		BigDecimal excess = new BigDecimal("335.349");
		AnomalyDetected event = new AnomalyDetected(UUID.randomUUID(), UUID.randomUUID(), building,
				"NON_WORKING_DAY_HIGH_USAGE", LocalDate.of(2026, 10, 3), LocalDate.of(2026, 10, 4), List.of(),
				new BigDecimal("460.422"), new BigDecimal("125.073"), excess, new BigDecimal("2.68"), null);
		tx.executeWithoutResult(s -> publisher.publishEvent(event));
		await(() -> !references(building).isEmpty());
		return references(building).getFirst();
	}

	private List<String> references(UUID building) {
		return jdbc.sql("SELECT reference FROM anomaly_case WHERE building_id = ?").param(building).query(String.class)
			.list();
	}

	private String etag(String ref, String user) {
		return get("/api/v1/cases/" + ref, token(user)).headers().firstValue("ETag").orElseThrow();
	}

	private HttpResponse<String> post(String ref, String action, String user, String ifMatch, String body) {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url("/api/v1/cases/" + ref + "/" + action)))
			.header("Authorization", "Bearer " + token(user)).header("Content-Type", "application/json")
			.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		if (ifMatch != null) {
			request.header("If-Match", ifMatch);
		}
		return send(request.build());
	}

	private static List<String> refs(HttpResponse<String> response) {
		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		return JSON.readTree(response.body()).get("items").valueStream().map(i -> i.get("reference").asString())
			.toList();
	}

	private String url(String path) {
		return "http://localhost:" + port + path;
	}

	private static String token(String user) {
		return TOKENS.computeIfAbsent(user, IntegrationTestSupport::userToken);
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
