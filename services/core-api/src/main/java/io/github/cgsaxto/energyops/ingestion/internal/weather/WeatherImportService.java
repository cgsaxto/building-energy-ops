package io.github.cgsaxto.energyops.ingestion.internal.weather;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.buildings.StationDirectory;
import io.github.cgsaxto.energyops.buildings.StationDirectory.Station;
import io.github.cgsaxto.energyops.ingestion.WeatherRevised;
import io.github.cgsaxto.energyops.ingestion.domain.MetEireannHourlyParser;
import io.github.cgsaxto.energyops.ingestion.internal.weather.WeatherStore.Provenance;
import io.github.cgsaxto.energyops.ingestion.internal.weather.WeatherStore.Row;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Imports hourly temperatures from Met Éireann (monthly, authoritative) and Open-Meteo (daily, pinned
 * model) with provenance, and announces changes of effective values (ADR-0018).
 */
@Service
@EnableConfigurationProperties(WeatherProperties.class)
public class WeatherImportService {

	private static final Logger log = LoggerFactory.getLogger(WeatherImportService.class);

	static final String OPEN_METEO_PRODUCT = "historical-forecast-api/v1/forecast";

	/** What an import did, for the API and logs. */
	public record Outcome(String stationId, String source, int observations, int hoursChanged, boolean skipped,
			String dataVersion) {
	}

	private final StationDirectory stations;

	private final WeatherStore store;

	private final ApplicationEventPublisher events;

	private final TransactionTemplate tx;

	private final WeatherProperties properties;

	private final RestClient http;

	private final JsonMapper json;

	private final Clock clock;

	WeatherImportService(StationDirectory stations, WeatherStore store, ApplicationEventPublisher events,
			TransactionTemplate tx, WeatherProperties properties, RestClient.Builder http, JsonMapper json,
			Optional<Clock> clock) {
		this.stations = stations;
		this.store = store;
		this.events = events;
		this.tx = tx;
		this.properties = properties;
		this.http = http.defaultHeader(HttpHeaders.USER_AGENT, properties.userAgent()).build();
		this.json = json;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	/** Downloads the station's Met Éireann file unless its Last-Modified is unchanged since the last import. */
	public Outcome importMetEireann(String stationId) {
		Station station = station(stationId);
		String file = "hly" + station.metEireannStationNumber() + ".csv";
		String url = properties.metEireannBaseUrl().resolve(file).toString();
		String lastModified = http.head().uri(url).retrieve().toBodilessEntity().getHeaders()
			.getFirst(HttpHeaders.LAST_MODIFIED);
		Optional<String> previous = store.latestMetEireannVersion(stationId);
		// Without a Last-Modified header there's nothing to compare, so always download.
		if (lastModified != null && previous.isPresent() && previous.get().startsWith(lastModified + ";")) {
			log.info("Met Éireann {} unchanged since {}; skipped", file, lastModified);
			return new Outcome(stationId, "MET_EIREANN", 0, 0, true, previous.get());
		}
		// Re-import a margin before the latest stored observation, to pick up Met Éireann's QC corrections.
		Instant since = store.latestObservation(stationId, "MET_EIREANN")
			.map(latest -> latest.minus(60, ChronoUnit.DAYS))
			.orElse(properties.since().atStartOfDay().toInstant(ZoneOffset.UTC));
		Downloaded downloaded = http.get().uri(url).exchange((request, response) -> {
			MessageDigest sha = sha256();
			try (InputStream body = new DigestInputStream(response.getBody(), sha)) {
				MetEireannHourlyParser.Result parsed = MetEireannHourlyParser.parse(
						new InputStreamReader(body, StandardCharsets.ISO_8859_1), since);
				body.transferTo(java.io.OutputStream.nullOutputStream()); // finish the digest
				return new Downloaded(parsed, HexFormat.of().formatHex(sha.digest()));
			}
		});
		String version = Objects.toString(lastModified, "no-last-modified") + ";sha256=" + downloaded.sha256();
		List<Row> rows = downloaded.parsed().observations().stream()
			.map(o -> new Row(o.observedAt(), o.airTempC())).toList();
		int changed = apply(stationId, rows, new Provenance("MET_EIREANN", file, null, version, clock.instant()));
		return new Outcome(stationId, "MET_EIREANN", rows.size(), changed, false, version);
	}

	/** Imports Open-Meteo values for whole UTC days {@code from..to} (inclusive) with the pinned model. */
	public Outcome importOpenMeteo(String stationId, LocalDate from, LocalDate to) {
		Station station = station(stationId);
		String url = UriComponentsBuilder.fromUri(properties.openMeteoUrl())
			.queryParam("latitude", station.latitude().toPlainString())
			.queryParam("longitude", station.longitude().toPlainString())
			.queryParam("hourly", "temperature_2m")
			.queryParam("timezone", "UTC")
			.queryParam("start_date", from)
			.queryParam("end_date", to)
			.queryParam("models", properties.openMeteoModel())
			.build().toUriString();
		JsonNode body = json.readTree(http.get().uri(url).retrieve().body(String.class));
		JsonNode times = body.at("/hourly/time");
		JsonNode temps = body.at("/hourly/temperature_2m");
		List<Row> rows = new ArrayList<>();
		for (int i = 0; i < times.size(); i++) {
			if (!temps.get(i).isNull()) {
				rows.add(new Row(java.time.LocalDateTime.parse(times.get(i).asString()).toInstant(ZoneOffset.UTC),
						temps.get(i).decimalValue().setScale(2, java.math.RoundingMode.HALF_UP)));
			}
		}
		String version = "generationtime_ms=" + body.path("generationtime_ms").asString("") + ";start=" + from + ";end=" + to;
		int changed = apply(stationId, rows,
				new Provenance("OPEN_METEO", OPEN_METEO_PRODUCT, properties.openMeteoModel(), version, clock.instant()));
		return new Outcome(stationId, "OPEN_METEO", rows.size(), changed, false, version);
	}

	/** Daily job: Open-Meteo for recent days Met Éireann hasn't published yet, up to yesterday (UTC). */
	public List<Outcome> importRecentOpenMeteo() {
		LocalDate yesterday = LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(1);
		LocalDate earliest = yesterday.minusDays(properties.recentDays() - 1L);
		List<Outcome> outcomes = new ArrayList<>();
		for (Station station : stations.stations()) {
			LocalDate from = store.latestObservation(station.id(), "MET_EIREANN")
				.map(latest -> LocalDate.ofInstant(latest, ZoneOffset.UTC).plusDays(1))
				.filter(day -> day.isAfter(earliest)).orElse(earliest);
			if (!from.isAfter(yesterday)) {
				outcomes.add(importOpenMeteo(station.id(), from, yesterday));
			}
		}
		return outcomes;
	}

	public List<Outcome> importAllMetEireann() {
		return stations.stations().stream().map(s -> importMetEireann(s.id())).toList();
	}

	/** Upserts in one transaction and publishes WeatherRevised for hours whose effective value changed. */
	private int apply(String stationId, List<Row> rows, Provenance provenance) {
		if (rows.isEmpty()) {
			return 0;
		}
		Instant from = rows.stream().map(Row::observedAt).min(Instant::compareTo).orElseThrow();
		Instant to = rows.stream().map(Row::observedAt).max(Instant::compareTo).orElseThrow();
		Integer changed = tx.execute(status -> {
			Map<Instant, BigDecimal> before = store.effective(stationId, from, to);
			store.upsert(stationId, rows, provenance);
			Map<Instant, BigDecimal> after = store.effective(stationId, from, to);
			List<Instant> revised = before.entrySet().stream()
				.filter(e -> after.get(e.getKey()) != null && after.get(e.getKey()).compareTo(e.getValue()) != 0)
				.map(Map.Entry::getKey).sorted().toList();
			if (!revised.isEmpty()) {
				events.publishEvent(new WeatherRevised(stationId, revised.getFirst(), revised.getLast(), revised.size()));
			}
			return revised.size();
		});
		return changed == null ? 0 : changed;
	}

	private Station station(String id) {
		return stations.station(id).orElseThrow(() -> new NotFoundException("No weather station " + id));
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private record Downloaded(MetEireannHourlyParser.Result parsed, String sha256) {
	}
}
