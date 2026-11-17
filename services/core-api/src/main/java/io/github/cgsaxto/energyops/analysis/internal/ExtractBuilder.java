package io.github.cgsaxto.energyops.analysis.internal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.BuildingInfo;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.PlannedActivity;
import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.ingestion.MeterDataQuery;
import io.github.cgsaxto.energyops.ingestion.MeterDataQuery.HourlyConsumption;
import io.github.cgsaxto.energyops.ingestion.MeterDataQuery.HourlyTemperature;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.time.DublinTime;

import org.springframework.stereotype.Component;

/**
 * Builds {@code extract.csv.gz} for one building and local date range (ADR-0004, ADR-0021). Columns follow
 * contracts/analysis/extract-columns.json; a test compares {@link #COLUMNS} with that file.
 *
 * <p>Day types come from Java only (ADR-0010). An hour is occupied during operating hours on organisation working
 * days, or inside a planned activity (BLD-06). {@code excluded} marks hours never to train on (ANA-05): planned
 * activities, and the days of anomaly candidates unless labelled false positives ({@link TrainingExclusions}).
 */
@Component
class ExtractBuilder {

	static final List<String> COLUMNS = List.of("hour_start_utc", "local_date", "local_hour_of_week", "kwh",
			"intervals_expected", "intervals_present", "intervals_estimated", "dq_flagged", "day_type", "occupied",
			"planned_activity", "air_temp_c", "weather_source", "excluded");

	private final MeterDataQuery data;

	private final BuildingDirectory buildings;

	private final TrainingExclusions exclusions;

	private final WorkingCalendar workingCalendar;

	ExtractBuilder(MeterDataQuery data, BuildingDirectory buildings, TrainingExclusions exclusions,
			WorkingCalendar workingCalendar) {
		this.data = data;
		this.buildings = buildings;
		this.exclusions = exclusions;
		this.workingCalendar = workingCalendar;
	}

	record Extract(byte[] gzip, String sha256, int rows) {
	}

	Extract build(BuildingInfo building, LocalDate from, LocalDate to) {
		OrganisationCalendar calendar = workingCalendar.current();
		Instant start = DublinTime.startOfDay(from);
		Instant end = DublinTime.startOfDay(to.plusDays(1));
		Map<Instant, HourlyConsumption> consumption = data.hourlyConsumption(building.meterIds(), start, end);
		Map<Instant, HourlyTemperature> weather = data.hourlyTemperature(building.stationId(), start, end);
		Set<Instant> flagged = data.flaggedHours(building.meterIds(), start, end);
		List<PlannedActivity> activities = buildings.plannedActivities(building.id(), start, end);
		Set<LocalDate> excludedDays = exclusions.excludedDays(building.id(), from, to);
		int expected = 2 * building.meterIds().size();

		StringBuilder csv = new StringBuilder(String.join(",", COLUMNS)).append('\n');
		int rows = 0;
		for (Instant hour = start; hour.isBefore(end); hour = hour.plus(Duration.ofHours(1))) {
			ZonedDateTime local = hour.atZone(DublinTime.ZONE);
			LocalDate date = local.toLocalDate();
			boolean working = calendar.isWorkingDay(date);
			LocalTime time = local.toLocalTime();
			boolean planned = covered(activities, hour);
			boolean occupied = planned
					|| working && !time.isBefore(building.openingTime()) && time.isBefore(building.closingTime());
			boolean excluded = planned || excludedDays.contains(date);
			HourlyConsumption c = consumption.get(hour);
			HourlyTemperature t = weather.get(hour);
			csv.append(hour).append(',')
				.append(date).append(',')
				.append((local.getDayOfWeek().getValue() - 1) * 24 + local.getHour()).append(',')
				.append(c == null ? "" : plain(c.kwh())).append(',')
				.append(expected).append(',')
				.append(c == null ? 0 : c.intervalsPresent()).append(',')
				.append(c == null ? 0 : c.intervalsEstimated()).append(',')
				.append(flagged.contains(hour)).append(',')
				.append(working ? "WORKING" : "NON_WORKING").append(',')
				.append(occupied).append(',')
				.append(planned).append(',')
				.append(t == null ? "" : plain(t.airTempC())).append(',')
				.append(t == null ? "" : t.source()).append(',')
				.append(excluded).append('\n');
			rows++;
		}
		byte[] gzip = gzip(csv.toString().getBytes(StandardCharsets.UTF_8));
		return new Extract(gzip, sha256(gzip), rows);
	}

	private static boolean covered(List<PlannedActivity> activities, Instant hour) {
		for (PlannedActivity activity : activities) {
			if (activity.covers(hour)) {
				return true;
			}
		}
		return false;
	}

	/** Plain decimal notation without trailing zeros, as the contract requires ({@code -?\d+(\.\d+)?}). */
	private static String plain(BigDecimal value) {
		return value.stripTrailingZeros().toPlainString();
	}

	private static byte[] gzip(byte[] data) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
			gz.write(data);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return out.toByteArray();
	}

	static String sha256(byte[] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
