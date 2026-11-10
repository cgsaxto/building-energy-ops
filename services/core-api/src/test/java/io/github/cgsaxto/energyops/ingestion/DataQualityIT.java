package io.github.cgsaxto.energyops.ingestion;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.ingestion.domain.SyntheticHdf;
import io.github.cgsaxto.energyops.ingestion.internal.ImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import static org.assertj.core.api.Assertions.assertThat;

/** DQ-01 checks run inside the import and announce each finding once. Each test uses its own meter. */
@RecordApplicationEvents
class DataQualityIT extends IntegrationTestSupport {

	@Autowired
	ImportService importService;

	@Autowired
	ApplicationEvents events;

	private void registerMeter(String mprn) {
		assertThat(postJson("/api/v1/buildings/DUB-01/meters", userToken("energy.manager"), "{\"mprn\":\"" + mprn + "\"}")
			.statusCode()).isEqualTo(201);
	}

	private void importFile(String content, String sourceAsOf) {
		assertThat(upload("/api/v1/imports", ingestionToken("readings:write"), "dq.csv", content,
				Map.of("sourceAsOf", sourceAsOf)).statusCode()).isIn(200, 202);
		importService.processPending();
	}

	private List<JsonNode> findings(String mprn) {
		JsonNode all = JSON.readTree(get("/api/v1/data-quality?from=2026-01-01&to=2026-12-31",
				userToken("energy.manager")).body());
		return all.valueStream().filter(f -> f.get("mprn").asString().equals(mprn)).toList();
	}

	@Test
	void tenHourGapOnTheDemoDayIsFoundOnceAndAnnounced() {
		String mprn = "10000000801";
		registerMeter(mprn);
		LocalDate gapDay = LocalDate.of(2026, 10, 13);
		List<String> lines = new ArrayList<>(SyntheticHdf.lines(mprn, gapDay.minusDays(1), gapDay.plusDays(1), "kW", true));
		lines.removeIf(l -> l.contains("13-10-2026 0") || l.contains("13-10-2026 10:00")); // 00:30..10:00 ends: 20 intervals

		importFile(SyntheticHdf.file(lines), "2026-10-15T05:00:00Z");
		// The same gap arrives again in a later, otherwise identical file: no second finding or event.
		importFile(SyntheticHdf.file(lines) + "\n", "2026-10-16T05:00:00Z");

		assertThat(findings(mprn)).singleElement().satisfies(f -> {
			assertThat(f.get("type").asString()).isEqualTo("MISSING_INTERVALS");
			assertThat(f.get("day").asString()).isEqualTo("2026-10-13");
			assertThat(f.get("buildingCode").asString()).isEqualTo("DUB-01");
			assertThat(f.at("/detail/present").asInt()).isEqualTo(28);
		});
		assertThat(events.stream(DataQualityIssueFound.class).filter(e -> e.day().equals(gapDay))).hasSize(1);
	}

	@Test
	void sixHourFlatlineIsFound() {
		String mprn = "10000000802";
		registerMeter(mprn);
		LocalDate day = LocalDate.of(2026, 9, 9);
		List<String> lines = new ArrayList<>(SyntheticHdf.lines(mprn, day, day, "kWh", false));
		for (int hour = 8; hour < 14; hour++) { // ends 08:30 .. 14:00 -> 12 intervals at the same value
			for (String minute : new String[] { "30", "00" }) {
				String end = "09-09-2026 " + (minute.equals("00") ? "%02d".formatted(hour + 1) : "%02d".formatted(hour)) + ":" + minute;
				lines.replaceAll(l -> l.endsWith(end) ? l.replaceFirst(",[0-9.]+,", ",0.700,") : l);
			}
		}

		importFile(SyntheticHdf.file(lines), "2026-09-11T05:00:00Z");

		assertThat(findings(mprn)).extracting(f -> f.get("type").asString()).containsExactly("FLATLINE");
	}

	@Test
	void threeEstimatedDaysAreAStreak() {
		String mprn = "10000000803";
		registerMeter(mprn);
		StringBuilder csv = new StringBuilder("mprn,interval_start,kwh,quality\n");
		for (int day = 1; day <= 3; day++) {
			for (int half = 0; half < 48; half++) {
				csv.append(mprn).append(",2026-11-0").append(day).append("T")
					.append("%02d:%02d".formatted(half / 2, (half % 2) * 30)).append("Z,")
					.append(1 + half % 7).append(".0,ESTIMATED\n");
			}
		}

		importFile(csv.toString(), "2026-11-05T05:00:00Z");

		assertThat(findings(mprn)).singleElement().satisfies(f -> {
			assertThat(f.get("type").asString()).isEqualTo("ESTIMATED_STREAK");
			assertThat(f.get("day").asString()).isEqualTo("2026-11-01");
			assertThat(f.at("/detail/days").asInt()).isEqualTo(3);
		});
	}

	@Test
	void invalidRangeIsABadRequest() {
		assertThat(get("/api/v1/data-quality?from=2026-01-01&to=2028-01-01", userToken("energy.manager")).statusCode())
			.isEqualTo(400);
		assertThat(get("/api/v1/data-quality?from=2026-01-01&to=2026-01-31", userToken("fm.cork")).statusCode())
			.isEqualTo(403);
	}
}
