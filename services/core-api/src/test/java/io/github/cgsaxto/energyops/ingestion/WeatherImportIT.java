package io.github.cgsaxto.energyops.ingestion;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import io.github.cgsaxto.energyops.IntegrationTestSupport;
import io.github.cgsaxto.energyops.ingestion.internal.weather.WeatherImportService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Weather import against local stand-ins for Met Éireann and Open-Meteo (no internet in tests):
 * provenance, source precedence, change events and skipping unchanged files (ADR-0018).
 */
@RecordApplicationEvents
class WeatherImportIT extends IntegrationTestSupport {

	static final AtomicReference<String> MET_BODY = new AtomicReference<>();

	static final AtomicReference<String> MET_LAST_MODIFIED = new AtomicReference<>("Sat, 07 Nov 2026 15:42:58 GMT");

	static final AtomicInteger MET_DOWNLOADS = new AtomicInteger();

	static final AtomicReference<String> OPEN_METEO_QUERY = new AtomicReference<>();

	static final HttpServer STUB;

	static {
		try {
			STUB = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		}
		catch (IOException e) {
			throw new IllegalStateException(e);
		}
		STUB.createContext("/met/hly3904.csv", exchange -> {
			exchange.getResponseHeaders().add("Last-Modified", MET_LAST_MODIFIED.get());
			if ("HEAD".equals(exchange.getRequestMethod())) {
				exchange.sendResponseHeaders(200, -1);
				exchange.close();
				return;
			}
			MET_DOWNLOADS.incrementAndGet();
			respond(exchange, MET_BODY.get(), "text/csv");
		});
		STUB.createContext("/om", exchange -> {
			OPEN_METEO_QUERY.set(exchange.getRequestURI().getQuery());
			respond(exchange, """
					{"latitude":51.85,"longitude":-8.5,"generationtime_ms":0.25,"hourly_units":{"temperature_2m":"°C"},
					 "hourly":{"time":["2026-10-31T21:00","2026-10-31T22:00","2026-10-31T23:00"],
					           "temperature_2m":[11.4,12.2,null]}}
					""", "application/json");
		});
		STUB.start();
	}

	static void respond(HttpExchange exchange, String body, String type) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", type);
		exchange.sendResponseHeaders(200, bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	@DynamicPropertySource
	static void weatherEndpoints(DynamicPropertyRegistry registry) {
		String base = "http://localhost:" + STUB.getAddress().getPort();
		registry.add("energyops.weather.met-eireann-base-url", () -> base + "/met/");
		registry.add("energyops.weather.open-meteo-url", () -> base + "/om");
	}

	@Autowired
	WeatherImportService weather;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	ApplicationEvents events;

	private static String metFile(String temp2200) {
		return """
				Station Name: CORK AIRPORT

				date,ind,rain,ind,temp,ind,wetb,dewpt,vappr,rhum,msl,ind,wdsp,ind,wddir,ww,w,sun,vis,clht,clamt
				31-oct-2026 21:00,0,0.0,0,11.4,0,10.5,10.2,12.4,95,1034.1,2,10,2,320,2,11,0.0,20000,6,7
				31-oct-2026 22:00,0,0.0,0,%s,0,10.5,10.2,12.4,95,1034.1,2,10,2,320,2,11,0.0,20000,6,7
				31-oct-2026 23:00,2,0.0,0,10.6,0,10.5,10.4,12.6,99,1034.3,2,10,2,340,50,52,0.0,7000,2,7
				""".formatted(temp2200);
	}

	private List<Map<String, Object>> effective() {
		return jdbc.sql("""
				SELECT observed_at, air_temp_c::text AS temp, source, model FROM weather_observation_current
				WHERE station_id = 'cork-airport' AND observed_at BETWEEN '2026-10-31T21:00Z' AND '2026-10-31T23:00Z'
				ORDER BY observed_at
				""").query().listOfRows();
	}

	@Test
	void openMeteoFillsFirstThenMetEireannTakesOverAndUnchangedFilesAreSkipped() {
		// 1. Daily import: model values, pinned model sent to the API, null hour dropped.
		WeatherImportService.Outcome om = weather.importOpenMeteo("cork-airport", LocalDate.of(2026, 10, 31),
				LocalDate.of(2026, 10, 31));
		assertThat(om.observations()).isEqualTo(2);
		assertThat(OPEN_METEO_QUERY.get()).contains("models=ukmo_seamless").contains("timezone=UTC");
		assertThat(effective()).extracting(r -> r.get("source"), r -> r.get("model")).containsOnly(
				org.assertj.core.groups.Tuple.tuple("OPEN_METEO", "ukmo_seamless"));

		// 2. Monthly release: station values win; only the hour whose value differs counts as revised.
		MET_BODY.set(metFile("10.9"));
		WeatherImportService.Outcome met = weather.importMetEireann("cork-airport");
		assertThat(met.skipped()).isFalse();
		assertThat(met.hoursChanged()).isEqualTo(1); // 22:00: 12.2 -> 10.9 (21:00 equal, 23:00 was absent)
		assertThat(effective()).extracting(r -> r.get("temp"), r -> r.get("source")).containsExactly(
				org.assertj.core.groups.Tuple.tuple("11.40", "MET_EIREANN"),
				org.assertj.core.groups.Tuple.tuple("10.90", "MET_EIREANN"),
				org.assertj.core.groups.Tuple.tuple("10.60", "MET_EIREANN"));
		assertThat(events.stream(WeatherRevised.class)).singleElement()
			.satisfies(e -> assertThat(e.hoursChanged()).isEqualTo(1));
		assertThat(jdbc.sql("""
				SELECT data_version FROM weather_observation
				WHERE station_id = 'cork-airport' AND source = 'MET_EIREANN' LIMIT 1
				""").query(String.class).single()).startsWith("Sat, 07 Nov 2026 15:42:58 GMT;sha256=");

		// 3. Same Last-Modified: HEAD only, no download.
		int downloads = MET_DOWNLOADS.get();
		assertThat(weather.importMetEireann("cork-airport").skipped()).isTrue();
		assertThat(MET_DOWNLOADS.get()).isEqualTo(downloads);

		// 4. QC correction in a new release: downloaded again, value updated, announced.
		MET_LAST_MODIFIED.set("Mon, 07 Dec 2026 15:40:00 GMT");
		MET_BODY.set(metFile("10.8"));
		assertThat(weather.importMetEireann("cork-airport").hoursChanged()).isEqualTo(1);
		assertThat(effective().get(1).get("temp")).isEqualTo("10.80");
	}

	@Test
	void onlyTheEnergyManagerMayTriggerImports() {
		assertThat(postEmpty("/api/v1/weather/imports/met-eireann", userToken("fm.cork")).statusCode()).isEqualTo(403);
		assertThat(postEmpty("/api/v1/weather/imports/open-meteo?station=nowhere&from=2026-10-31&to=2026-10-31",
				userToken("energy.manager")).statusCode()).isEqualTo(404);
	}
}
